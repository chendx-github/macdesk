package com.macwin.app;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;

import java.util.ArrayList;
import java.util.List;

/**
 * 右下角托盘按钮弹出的**统一设置面板**（per-app + 全局都收在这里）。
 *
 * <h3>为什么要重做</h3>
 * 以前设置散在三处：顶部小箭头里的 11 行控制台、标题栏徽标（点一下循环 dpi）、右下角托盘的 4 行。
 * 用户要求：**App 相关的和 App 无关的设置全部集中到右下角这一个面板**，并且要紧凑、
 * 多用二级菜单/下拉，不要什么都靠“点一下循环到下一个值”。
 *
 * <h3>结构（手风琴 + 下拉）</h3>
 * <pre>
 *   ┌ 设置 ─────────────── 设置 ┐
 *   │ ▸ 当前 App  设置         │ ← 只展开一节，默认这节
 *   │   分辨率     1080×1920 ▾ │ ← ENUM：点开下拉子菜单（二级菜单）
 *   │   密度         320 dpi ▾ │
 *   │   适配       保持比例  ◉ │ ← TOGGLE：整行点即切换，右侧画开关
 *   │   全屏             ○     │
 *   │   [重启] [停止] [关闭]    │ ← ACTIONS：一行三个按钮
 *   │ ▸ 桌面                   │
 *   │ ▸ 系统      窗口 2 · 60fps │
 *   └─────────────────────────┘
 * </pre>
 *
 * 手风琴保证高度不会超出屏幕（1080px 屏只有 360dp 高）；下拉是真正的二级菜单，
 * 选完即收起，不用“连点 N 次转到目标值”。绘制与命中共用同一套 {@link #rowTops} 几何，
 * 避免两套算法对不齐（旧 ConsolePanel 的老毛病）。
 *
 * <h3>tab 模式（{@link #tabs}）</h3>
 * App 面板的分区太多（17 行 ≈ 392dp），手风琴一展开就比 360dp 的屏还高，最后一行被下沿裁掉。
 * 所以分区改成顶部一排标签，一次只铺当前这组：总高只跟一组行数有关，再也不会超出屏幕。
 * trayPanel 高度够用，仍然走手风琴（{@code tabs=false}）。
 */
final class SettingsPanel {

    // 行类型
    static final int KIND_SECTION = 0;   // 分区标题（可展开）
    static final int KIND_TOGGLE = 1;    // 开关：整行点即切换
    static final int KIND_ENUM = 2;      // 下拉：点开二级菜单选一个
    static final int KIND_ACTION = 3;    // 按钮行：整行点一下
    static final int KIND_INFO = 4;      // 只读
    static final int KIND_ACTIONS = 5;   // 一行多个按钮（最多 3 个）
    static final int KIND_STEPPER = 6;   // 步进行：右侧 [−] 值 [+]，命中写 hitAction 0/1
    static final int KIND_SLIDER = 7;    // 滑条行：整行可拖（0..1 映射到 min..max）+ 右侧 [−][+]

    /** 一行的数据。由 DesktopView 每帧现造（十几行，可忽略开销），永远反映真实状态。 */
    static final class Row {
        final String key;
        final int kind;
        /** 右侧显示文本（信息/Toggle 就是自绘开关）。 */
        String val;
        boolean on;
        Runnable act;
        /** ENUM 用。 */
        String[] opts;
        Runnable[] optActs;
        int selected = -1;
        /** ACTIONS 用。 */
        String[] acts;
        Runnable[] actRuns;
        /** STEPPER 用：[0]=减、[1]=加。 */
        Runnable[] stepActs;
        /** STEPPER 的提示（例如被合法域夹取时的说明），画在值下方。 */
        String note;
        /**
         * 置灰：这一行**看得见**（几何不变 → 视觉矩形 == 命中矩形），但点了不生效，
         * 右侧用 {@link #note} 写一行原因。为什么要有它：远端窗口做不到的能力（改屏规格等）
         * 必须"置灰 + 说原因"，而不是另做一个远端专有面板（用户 R15 的硬要求）。
         */
        boolean disabled;
        /** SLIDER 用：值域、当前值、单位与回调。 */
        int vmin, vmax, value;
        String unit;
        Slider cb;

        interface Slider {
            void onSlide(int value);
        }

        Row(String key, int kind) {
            this.key = key;
            this.kind = kind;
        }

        static Row section(String title) {
            return new Row(title, KIND_SECTION);
        }

        static Row info(String key, String val) {
            Row r = new Row(key, KIND_INFO);
            r.val = val;
            return r;
        }

        static Row toggle(String key, boolean on, Runnable act) {
            Row r = new Row(key, KIND_TOGGLE);
            r.on = on;
            r.act = act;
            return r;
        }

        static Row action(String key, String val, Runnable act) {
            Row r = new Row(key, KIND_ACTION);
            r.val = val;
            r.act = act;
            return r;
        }

        static Row actions(String key, String[] acts, Runnable[] runs) {
            Row r = new Row(key, KIND_ACTIONS);
            r.acts = acts;
            r.actRuns = runs;
            return r;
        }

        static Row stepper(String key, String val, Runnable dec, Runnable inc) {
            Row r = new Row(key, KIND_STEPPER);
            r.val = val;
            r.stepActs = new Runnable[]{dec, inc};
            return r;
        }

        static Row slider(String key, int value, int min, int max, String unit, Slider cb) {
            Row r = new Row(key, KIND_SLIDER);
            r.value = value;
            r.vmin = min;
            r.vmax = Math.max(min + 1, max);
            r.unit = unit;
            r.cb = cb;
            r.val = value + unit;
            return r;
        }

        /** 把一行置灰并写原因（面板里凡"这类窗口做不到"的控件都走这里，不另写一套 UI）。 */
        static Row off(Row r, String why) {
            r.disabled = true;
            r.note = why;
            return r;
        }

        static Row enumRow(String key, String val, String[] opts, Runnable[] optActs, int sel) {
            Row r = new Row(key, KIND_ENUM);
            r.val = val;
            r.opts = opts;
            r.optActs = optActs;
            r.selected = sel;
            return r;
        }
    }

    // 尺寸（dp）：整套压得很紧，为的是 360dp 高的屏也能放开三个分区
    private static final float W_DP = 292f;
    private static final float HEAD_H_DP = 24f;
    private static final float SECTION_H_DP = 19f;
    private static final float ROW_H_DP = 21f;
    /** 滑条行更高：上面一行是「名称 + 数值 + [−][+]」，下面留给轨道。 */
    private static final float SLIDER_H_DP = 30f;
    private static final float FOOT_H_DP = 16f;
    private static final float PAD_DP = 10f;

    boolean open;
    /** 当前展开的分区序号（手风琴，只展开一个）。 */
    int expanded;
    /** 当前展开下拉的行序号（-1 = 没有）。 */
    int dropdown = -1;

    final RectF rect = new RectF();
    /** 下拉浮层的矩形（hitTest 优先它）。 */
    private final RectF dropRect = new RectF();
    private boolean dropUp;          // 浮层是否朝上展开（下方放不下时）
    /** 只有一个分区时：不画分区行（标题已经说明是哪个面板，避免重复占一行）。 */
    private boolean hideSection;
    /** 底部那行操作提示：托盘面板显示，App 面板不显示（省 16dp）。 */
    boolean showHint = true;
    /** tab 模式：分区画成顶部一排标签，只铺开当前这组（默认 false = 手风琴）。 */
    boolean tabs;
    /** 命中结果：点到了第几个标签（-1 = 没有）。 */
    int hitTab = -1;
    private static final float TAB_H_DP = 20f;
    private final List<RectF> tabRects = new ArrayList<>();

    /** 命中结果：行号 / 下拉选项 / ACTIONS 里的第几个按钮。 */
    int hitRow = -1, hitOpt = -1, hitAction = -1;

    private final List<Float> rowTops = new ArrayList<>();
    private final List<Integer> rowIndex = new ArrayList<>();
    private final List<Integer> sectionOf = new ArrayList<>();
    private int sectionsCount;

    float rowH(Ui ui) {
        return ui.dp(ROW_H_DP);
    }

    // ------------------------------------------------------------------ 布局

    /**
     * 定位。
     *
     * @param above {@code true} = 往上弹（右下角托盘按钮，全局设置）；
     *              {@code false} = 往下展开（窗口顶部箭头，per-App 设置，贴着那个窗口）
     * @param anchor 锚点：托盘按钮的矩形，或窗口上沿居中那条（宽度可给 0）
     */
    void layout(Ui ui, List<Row> rows, int screenW, int screenH, RectF anchor, boolean above) {
        sectionsCount = 0;
        for (Row r : rows) if (r.kind == KIND_SECTION) sectionsCount++;
        // tab 模式下「展开谁」就是「选中哪个标签」，必须恒有一个选中，否则一组都不画
        if (expanded < 0 || expanded >= sectionsCount) expanded = 0;

        // 手风琴才需要隐藏单分区行；tab 模式的分区行只当标签用，本来就不占行高
        hideSection = !tabs && sectionsCount <= 1;
        float w = Math.min(ui.dp(W_DP), screenW - ui.dp(16f));
        float h = ui.dp(HEAD_H_DP + PAD_DP * 0.5f + (showHint ? FOOT_H_DP : 0f)
                + (tabs ? TAB_H_DP : 0f))
                + ((!tabs && !hideSection) ? sectionsCount * ui.dp(SECTION_H_DP) : 0f)
                + rowsHeight(ui, rows);
        float left;
        float top;
        if (above) {
            float right = Math.min(screenW - ui.dp(8f), anchor.right);
            left = Math.max(ui.dp(8f), right - w);
            top = Math.max(ui.dp(8f), anchor.top - ui.dp(6f) - h);
        } else {
            // per-App 面板：水平居中于窗口上沿给的点，**往窗口内部**展开（不挡桌面其他内容）
            left = Math.max(ui.dp(8f),
                    Math.min(screenW - w - ui.dp(8f), anchor.centerX() - w / 2f));
            top = anchor.bottom + ui.dp(4f);
            if (top + h > screenH - ui.dp(8f)) {
                top = Math.max(ui.dp(8f), screenH - ui.dp(8f) - h);
            }
        }
        rect.set(left, top, left + w, top + h);

        // tab 模式：标题下面那条标签带，按分区数等分（绘制与命中共用这份矩形）
        tabRects.clear();
        if (tabs && sectionsCount > 0) {
            float tl = rect.left + ui.dp(PAD_DP * 0.6f);
            float tr = rect.right - ui.dp(PAD_DP * 0.6f);
            float tw = (tr - tl) / sectionsCount;
            float ty = rect.top + ui.dp(HEAD_H_DP);
            for (int i = 0; i < sectionsCount; i++) {
                tabRects.add(new RectF(tl + i * tw, ty, tl + (i + 1) * tw, ty + ui.dp(TAB_H_DP)));
            }
        }

        // 行 y 坐标 + 命中映射（绘制与命中都用它）
        rowTops.clear();
        rowIndex.clear();
        sectionOf.clear();
        float y = rect.top + ui.dp(HEAD_H_DP) + (tabs ? ui.dp(TAB_H_DP) : 0f);
        int sec = -1;
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            if (r.kind == KIND_SECTION) {
                sec++;
                if (tabs) continue;          // 分区行在 tab 模式下只当标签 → 不进行几何
                if (!hideSection) {          // 单分区时不登记 → 不画、不可点
                    rowTops.add(y);
                    rowIndex.add(i);
                    sectionOf.add(sec);
                    y += ui.dp(SECTION_H_DP);
                }
            } else if (sec == expanded) {
                rowTops.add(y);
                rowIndex.add(i);
                sectionOf.add(sec);
                y += rowHeight(ui, r);
            }
        }

        // 下拉浮层
        if (dropdown >= 0 && dropdown < rows.size()) {
            Row r = rows.get(dropdown);
            if (r.kind == KIND_ENUM && r.opts != null) {
                int rowTopIdx = rowIndex.indexOf(dropdown);
                if (rowTopIdx >= 0) {
                    float rowTop = rowTops.get(rowTopIdx);
                    float dh = r.opts.length * ui.dp(ROW_H_DP) + ui.dp(6f);
                    float dw = Math.min(ui.dp(176f), rect.width() - ui.dp(20f));
                    float dl = rect.right - ui.dp(8f) - dw;
                    float below = rowTop + ui.dp(ROW_H_DP);
                    // 方向：优先往下；下方空间不够且上方更宽裕就朝上
                    float spaceBelow = screenH - ui.dp(8f) - below;
                    float spaceAbove = rowTop - ui.dp(8f);
                    dropUp = dh > spaceBelow && spaceAbove > spaceBelow;
                    float dt = dropUp ? rowTop - dh : below;
                    // ★ 必须夹进屏幕：显示器只有 1080px 高，朝上展开很容易跑到屏幕外（实测整个浮层被裁）
                    float maxTop = screenH - ui.dp(8f) - dh;
                    dt = Math.max(ui.dp(8f), Math.min(maxTop, dt));
                    dl = Math.max(ui.dp(8f), Math.min(screenW - ui.dp(8f) - dw, dl));
                    dropRect.set(dl, dt, dl + dw, dt + dh);
                    logDropRect(ui, r);
                }
            } else {
                dropdown = -1;
            }
        } else {
            dropdown = -1;
            dropRect.setEmpty();
            loggedDrop.setEmpty();
        }
    }

    /** 上一次已打过的下拉浮层几何（只变化时打，面板每帧都会 layout）。 */
    private final RectF loggedDrop = new RectF();

    /**
     * 下拉浮层几何 + 每个选项的点击中心（**只变化时**一条）。
     *
     * <p>为什么面板要自己打这个：下拉是二级菜单、坐标靠计算不靠看，adb 自动化想点"第二个选项"
     * 只能从这行切线。没有它就只能拿截图估坐标（历史上点空过好几次）。
     */
    private void logDropRect(Ui ui, Row r) {
        if (loggedDrop.equals(dropRect)) return;
        loggedDrop.set(dropRect);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < r.opts.length; i++) {
            if (i > 0) sb.append(' ');
            sb.append(i).append('=').append((int) dropRect.centerX()).append(',')
                    .append((int) (dropRect.top + ui.dp(3f)
                            + ui.dp(ROW_H_DP) * (i + 0.5f)));
        }
        android.util.Log.i("MacDesk", "面板下拉 key=" + r.key
                + " rect=" + (int) dropRect.left + "," + (int) dropRect.top + ","
                + (int) dropRect.right + "," + (int) dropRect.bottom
                + " opts=" + r.opts.length + " at=" + sb);
    }

    /**
     * 可见行的"key:中心 y"清单（同一行内多个 → 空格分隔）。
     *
     * <p>为什么由面板自己报：行几何是面板内部算的（rowTops），外部再去推 header/tab/rowHeight
     * 一定会跑偏。adb 自动化点"哪一行"就按这份清单来，不靠截图估坐标（历史上点空过）。
     */
    String rowCenters(Ui ui, List<Row> rows) {
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < rowIndex.size(); k++) {
            Row r = rows.get(rowIndex.get(k));
            if (r.kind == KIND_SECTION) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(r.key).append(':').append((int) (rowTops.get(k) + rowHeight(ui, r) / 2f));
        }
        return sb.toString();
    }

    private static float min(float a, float b) {
        return a < b ? a : b;
    }

    /** 当前展开分区里各行的总高度（滑条行更高）。 */
    private float rowsHeight(Ui ui, List<Row> rows) {
        float h = 0f;
        int sec = -1;
        for (Row r : rows) {
            if (r.kind == KIND_SECTION) { sec++; continue; }
            if (sec != expanded) continue;
            h += ui.dp(r.kind == KIND_SLIDER ? SLIDER_H_DP : ROW_H_DP);
        }
        return h;
    }

    private static float rowHeight(Ui ui, Row r) {
        return ui.dp(r.kind == KIND_SLIDER ? SLIDER_H_DP
                : (r.kind == KIND_SECTION ? SECTION_H_DP : ROW_H_DP));
    }

    private int countRows(List<Row> rows) {
        int sec = -1, n = 0;
        for (Row r : rows) {
            if (r.kind == KIND_SECTION) {
                sec++;
            } else if (sec == expanded) {
                n++;
            }
        }
        return n;
    }

    // ------------------------------------------------------------------ 命中

    /**
     * @return 命中的行号；-1 = 面板外的空白。命中细项写在 {@link #hitOpt} / {@link #hitAction}。
     */
    int hit(Ui ui, List<Row> rows, float x, float y) {
        hitRow = -1;
        hitOpt = -1;
        hitAction = -1;
        hitTab = -1;
        // ① 下拉浮层优先（它盖在面板上面）
        if (dropdown >= 0 && !dropRect.isEmpty() && dropRect.contains(x, y)) {
            Row r = rows.get(dropdown);
            int idx = (int) ((y - dropRect.top - ui.dp(3f)) / ui.dp(ROW_H_DP));
            if (idx >= 0 && idx < r.opts.length) {
                hitRow = dropdown;
                hitOpt = idx;
            }
            return hitRow;
        }
        if (!rect.contains(x, y)) return -1;
        // ①.5 tab 标签：返回 -1（不是行），由调用方先看 hitTab 再决定切组
        if (tabs) {
            for (int i = 0; i < tabRects.size(); i++) {
                if (tabRects.get(i).contains(x, y)) {
                    hitTab = i;
                    return -1;
                }
            }
        }
        // ② 面板内的行
        for (int k = 0; k < rowIndex.size(); k++) {
            float top = rowTops.get(k);
            float h = rowHeight(ui, rows.get(rowIndex.get(k)));
            if (y >= top && y < top + h) {
                int idx = rowIndex.get(k);
                hitRow = idx;
                Row r = rows.get(idx);
                // 置灰行：可命中（调用方要能打一行"点了但disabled"），但没有任何细项可执行
                if (r.disabled) return hitRow;
                if (r.kind == KIND_STEPPER) {
                    // 右侧 [−][+]：各占 22dp，中间是数值
                    float bw = ui.dp(22f);
                    float plusL = rect.right - ui.dp(PAD_DP) - bw;
                    float minusL = plusL - ui.dp(4f) - bw;
                    if (x >= minusL && x < minusL + bw) {
                        hitAction = 0;
                    } else if (x >= plusL && x <= plusL + bw) {
                        hitAction = 1;
                    }
                }
                if (r.kind == KIND_SLIDER) {
                    float bw = ui.dp(20f);
                    float plusL = rect.right - ui.dp(PAD_DP) - bw;
                    float minusL = plusL - ui.dp(3f) - bw;
                    if (x >= plusL) {
                        hitAction = 1;                     // +1
                    } else if (x >= minusL) {
                        hitAction = 0;                     // -1
                    } else {
                        hitAction = 2;                     // 拖/点轨道
                    }
                }
                if (r.kind == KIND_ACTIONS && r.acts != null) {
                    int n = Math.max(1, Math.min(3, r.acts.length));
                    float segW = rect.width() * 0.66f / n;
                    float segLeft = rect.right - ui.dp(PAD_DP) - segW * n;
                    if (x >= segLeft) {
                        int a = (int) ((x - segLeft) / segW);
                        hitAction = Math.max(0, Math.min(n - 1, a));
                    }
                }
                return hitRow;
            }
        }
        return -1;
    }

    // ------------------------------------------------------------------ 绘制

    void draw(Canvas c, Ui ui, List<Row> rows, String title, String footer) {
        float rad = ui.dp(9f);
        ui.softShadow(c, rect, rad, 12f, 5f, 12);
        ui.fill.setShader(null);
        ui.fill.setColor(0xF2161619);
        c.drawRoundRect(rect, rad, rad, ui.fill);
        ui.stroke.setStrokeWidth(1f);
        ui.stroke.setColor(0x22FFFFFF);
        c.drawRoundRect(rect, rad, rad, ui.stroke);

        // 标题
        ui.text.setTypeface(ui.medium);
        ui.text.setTextSize(ui.dp(9.6f));
        ui.text.setColor(0xFFEDEDF2);
        ui.text.setTextAlign(Paint.Align.LEFT);
        c.drawText(title == null ? "设置" : title, rect.left + ui.dp(PAD_DP),
                rect.top + ui.dp(16f), ui.text);
        if (footer != null) {
            ui.text.setTypeface(ui.mono);
            ui.text.setTextSize(ui.dp(7.6f));
            ui.text.setColor(0x77FFFFFF);
            ui.text.setTextAlign(Paint.Align.RIGHT);
            c.drawText(footer, rect.right - ui.dp(PAD_DP), rect.top + ui.dp(16f), ui.text);
            ui.text.setTextAlign(Paint.Align.LEFT);
        }

        // 标签带（先画，行在它下面）
        if (tabs) drawTabs(c, ui, rows);

        // 行
        int sec = -1;
        for (int k = 0; k < rowIndex.size(); k++) {
            Row r = rows.get(rowIndex.get(k));
            float top = rowTops.get(k);
            if (r.kind == KIND_SECTION) {
                sec = sectionOf.get(k);
                drawSection(c, ui, r, top, sec == expanded);
            } else {
                drawRow(c, ui, r, top, rowIndex.get(k) == dropdown);
            }
        }

        // 底部提示（很小，够看懂就够）
        if (showHint) {
            ui.text.setTypeface(ui.regular);
            ui.text.setTextSize(ui.dp(7.4f));
            ui.text.setColor(0x55FFFFFF);
            ui.text.setTextAlign(Paint.Align.LEFT);
            c.drawText(tabs ? "▸ 点标签切换分组 · 值带 ▾ 可下拉选择"
                            : "▸ 点分区切换 · 值带 ▾ 可下拉选择",
                    rect.left + ui.dp(PAD_DP), rect.bottom - ui.dp(5f), ui.text);
        }

        // 下拉浮层（最后画，压在上面）
        if (dropdown >= 0 && !dropRect.isEmpty() && dropdown < rows.size()) {
            drawDropdown(c, ui, rows.get(dropdown));
        }
        ui.text.setTextAlign(Paint.Align.LEFT);
    }

    /**
     * tab 模式的标签带：等宽格子，选中那格淡底 + 高亮字，居中；下面一条极细分隔线。
     * 只画文字不画边框，保持和面板其他部分同一套极简风格。
     */
    private void drawTabs(Canvas c, Ui ui, List<Row> rows) {
        if (tabRects.isEmpty()) return;
        int ti = 0;
        for (Row r : rows) {
            if (r.kind != KIND_SECTION) continue;
            if (ti >= tabRects.size()) break;
            RectF t = tabRects.get(ti);
            boolean sel = ti == expanded;
            if (sel) {
                ui.fill.setShader(null);
                ui.fill.setColor(0x1A8ECDFF);
                c.drawRoundRect(new RectF(t.left + ui.dp(1.5f), t.top + ui.dp(1f),
                        t.right - ui.dp(1.5f), t.bottom - ui.dp(1f)),
                        ui.dp(4f), ui.dp(4f), ui.fill);
            }
            ui.text.setTypeface(sel ? ui.medium : ui.regular);
            ui.text.setTextSize(ui.dp(8.8f));
            ui.text.setColor(sel ? 0xFF8ECDFF : 0x99FFFFFF);
            ui.text.setTextAlign(Paint.Align.CENTER);
            c.drawText(r.key, t.centerX(), t.centerY() + ui.dp(3.1f), ui.text);
            ti++;
        }
        ui.text.setTextAlign(Paint.Align.LEFT);
        // 标签带下面一条 1px 分隔线，把「切组」和「组内设置」分开
        ui.fill.setShader(null);
        ui.fill.setColor(0x14FFFFFF);
        c.drawRect(rect.left + ui.dp(7f), tabRects.get(0).bottom,
                rect.right - ui.dp(7f), tabRects.get(0).bottom + 1f, ui.fill);
    }

    /** 滑条轨道（绘制/拖动共用）：行底部那条细线。 */
    private void sliderTrack(Ui ui, float top, RectF out) {
        float left = rect.left + ui.dp(PAD_DP);
        float right = rect.right - ui.dp(PAD_DP);
        float y = top + ui.dp(SLIDER_H_DP) - ui.dp(7f);
        out.set(left, y - ui.dp(1.6f), right, y + ui.dp(1.6f));
    }

    /** 屏幕 x → 滑条值（夹在 min..max）。 */
    int sliderValueAt(Ui ui, Row r, float x) {
        RectF t = new RectF();
        // 顶层调用时行 top 由调用方给：这里用 hitRow 的 top（面板已 layout 过）
        int idx = rowIndex.indexOf(hitRow);
        float top = idx >= 0 ? rowTops.get(idx) : rect.top;
        sliderTrack(ui, top, t);
        float f = (x - t.left) / Math.max(1f, t.width());
        int v = Math.round(r.vmin + f * (r.vmax - r.vmin));
        return Math.max(r.vmin, Math.min(r.vmax, v));
    }

    private void drawSection(Canvas c, Ui ui, Row r, float top, boolean isOpen) {
        // 分区之间一条极细的分隔线（第一行不画）
        if (top > rect.top + ui.dp(HEAD_H_DP) + 1f) {
            ui.fill.setShader(null);
            ui.fill.setColor(0x14FFFFFF);
            c.drawRect(rect.left + ui.dp(7f), top, rect.right - ui.dp(7f), top + 1f, ui.fill);
        }
        float cy = top + ui.dp(SECTION_H_DP) / 2f + ui.dp(3.2f);
        ui.text.setTypeface(ui.medium);
        ui.text.setTextSize(ui.dp(8.8f));
        ui.text.setColor(isOpen ? 0xFF8ECDFF : 0x99FFFFFF);
        ui.text.setTextAlign(Paint.Align.LEFT);
        c.drawText((isOpen ? "▾ " : "▸ ") + r.key, rect.left + ui.dp(PAD_DP - 2f), cy, ui.text);
    }

    private void drawRow(Canvas c, Ui ui, Row r, float top, boolean isDropTarget) {
        float rowH = rowHeight(ui, r);
        float cy = top + rowH / 2f + ui.dp(3.1f);
        // 置灰行：灰字 + 右侧一行原因；行高与正常行一致（几何不变，命中不变）
        if (r.disabled) {
            ui.text.setTypeface(ui.regular);
            ui.text.setTextSize(ui.dp(8.8f));
            ui.text.setColor(0x4DFFFFFF);
            ui.text.setTextAlign(Paint.Align.LEFT);
            c.drawText(r.key, rect.left + ui.dp(PAD_DP), cy, ui.text);
            if (r.note != null) {
                ui.text.setTextSize(ui.dp(7.2f));
                ui.text.setColor(0x66FFFFFF);
                ui.text.setTextAlign(Paint.Align.RIGHT);
                c.drawText(r.note, rect.right - ui.dp(PAD_DP), cy, ui.text);
                ui.text.setTextAlign(Paint.Align.LEFT);
            }
            return;
        }
        // 下拉目标行加一层极淡底色，让"点开的是哪一行"看得出
        if (isDropTarget) {
            ui.fill.setShader(null);
            ui.fill.setColor(0x1A8ECDFF);
            c.drawRoundRect(new RectF(rect.left + ui.dp(4f), top, rect.right - ui.dp(4f),
                    top + rowH), ui.dp(4f), ui.dp(4f), ui.fill);
        }
        ui.text.setTypeface(ui.regular);
        ui.text.setTextSize(ui.dp(8.8f));
        ui.text.setColor(r.kind == KIND_INFO ? 0x77FFFFFF : 0xCCFFFFFF);
        ui.text.setTextAlign(Paint.Align.LEFT);
        c.drawText(r.key, rect.left + ui.dp(PAD_DP), cy, ui.text);

        float rightX = rect.right - ui.dp(PAD_DP);
        switch (r.kind) {
            case KIND_TOGGLE:
                drawSwitch(c, ui, rightX - ui.dp(26f), top + rowH / 2f - ui.dp(6f), r.on);
                break;
            case KIND_ENUM:
            case KIND_ACTION: {
                ui.text.setTypeface(ui.mono);
                ui.text.setTextSize(ui.dp(8.4f));
                ui.text.setColor(r.kind == KIND_ENUM ? 0xFFFFD60A : 0xFF8ECDFF);
                ui.text.setTextAlign(Paint.Align.RIGHT);
                String v = (r.val == null ? "" : r.val) + (r.kind == KIND_ENUM ? "  ▾" : "");
                c.drawText(v, rightX, cy, ui.text);
                ui.text.setTextAlign(Paint.Align.LEFT);
                break;
            }
            case KIND_STEPPER: {
                float bw = ui.dp(22f);
                float bh = Math.min(ui.dp(16f), rowH - ui.dp(4f));
                float bt = top + (rowH - bh) / 2f;
                float plusL = rightX - bw;
                float minusL = plusL - ui.dp(4f) - bw;
                drawStepBtn(c, ui, minusL, bt, bw, bh, "−");
                drawStepBtn(c, ui, plusL, bt, bw, bh, "+");
                ui.text.setTypeface(ui.mono);
                ui.text.setTextSize(ui.dp(8.6f));
                ui.text.setColor(0xFFFFD60A);
                ui.text.setTextAlign(Paint.Align.RIGHT);
                c.drawText(r.val == null ? "" : r.val, minusL - ui.dp(5f), cy, ui.text);
                if (r.note != null) {
                    ui.text.setTypeface(ui.regular);
                    ui.text.setTextSize(ui.dp(7.2f));
                    ui.text.setColor(0x66FFFFFF);
                    ui.text.setTextAlign(Paint.Align.LEFT);
                    c.drawText(r.note, rect.left + ui.dp(PAD_DP + 44f), cy, ui.text);
                }
                ui.text.setTextAlign(Paint.Align.LEFT);
                break;
            }
            case KIND_SLIDER: {
                float bw = ui.dp(20f);
                float bh = Math.min(ui.dp(14f), rowH - ui.dp(8f));
                float bt = top + ui.dp(3f);
                float plusL = rightX - bw;
                float minusL = plusL - ui.dp(3f) - bw;
                drawStepBtn(c, ui, minusL, bt, bw, bh, "−");
                drawStepBtn(c, ui, plusL, bt, bw, bh, "+");
                ui.text.setTypeface(ui.mono);
                ui.text.setTextSize(ui.dp(8.6f));
                ui.text.setColor(0xFFFFD60A);
                ui.text.setTextAlign(Paint.Align.RIGHT);
                c.drawText((r.val == null ? String.valueOf(r.value) : r.val),
                        minusL - ui.dp(5f), cy, ui.text);
                ui.text.setTextAlign(Paint.Align.LEFT);
                // 轨道
                RectF t = new RectF();
                sliderTrack(ui, top, t);
                ui.fill.setShader(null);
                ui.fill.setColor(0x22FFFFFF);
                c.drawRoundRect(t, t.height() / 2f, t.height() / 2f, ui.fill);
                float f = (r.value - r.vmin) / (float) Math.max(1, r.vmax - r.vmin);
                RectF done = new RectF(t.left, t.top, t.left + t.width() * f, t.bottom);
                ui.fill.setColor(0xFF8ECDFF);
                c.drawRoundRect(done, t.height() / 2f, t.height() / 2f, ui.fill);
                float kx = t.left + t.width() * f;
                ui.fill.setColor(0xFFEDEDF2);
                c.drawCircle(kx, t.centerY(), ui.dp(3.6f), ui.fill);
                break;
            }
            case KIND_ACTIONS: {
                if (r.acts == null) break;
                int n = Math.max(1, Math.min(3, r.acts.length));
                float segW = rect.width() * 0.66f / n;
                float segLeft = rect.right - ui.dp(PAD_DP) - segW * n;
                for (int i = 0; i < n; i++) {
                    RectF b = new RectF(segLeft + i * segW + ui.dp(1.5f),
                            top + ui.dp(2.5f),
                            segLeft + (i + 1) * segW - ui.dp(1.5f),
                            top + rowH - ui.dp(2.5f));
                    boolean danger = "关闭".equals(r.acts[i]) || "停止".equals(r.acts[i]);
                    ui.fill.setShader(null);
                    ui.fill.setColor(danger ? 0x33FF6B6B : 0x1FFFFFFF);
                    c.drawRoundRect(b, ui.dp(4f), ui.dp(4f), ui.fill);
                    ui.text.setTypeface(ui.medium);
                    ui.text.setTextSize(ui.dp(8f));
                    ui.text.setColor(danger ? 0xFFFF9A9A : 0xCCFFFFFF);
                    ui.text.setTextAlign(Paint.Align.CENTER);
                    c.drawText(r.acts[i], b.centerX(), b.centerY() + ui.dp(2.9f), ui.text);
                }
                ui.text.setTextAlign(Paint.Align.LEFT);
                break;
            }
            default:
                if (r.val != null) {
                    ui.text.setTypeface(ui.mono);
                    ui.text.setTextSize(ui.dp(8.2f));
                    ui.text.setColor(0x99FFFFFF);
                    ui.text.setTextAlign(Paint.Align.RIGHT);
                    c.drawText(r.val, rightX, cy, ui.text);
                    ui.text.setTextAlign(Paint.Align.LEFT);
                }
                break;
        }
    }

    /** 步进按钮：16dp 见方的小方块，命中区比它略大（在 hit 里按 22dp 算）。 */
    private void drawStepBtn(Canvas c, Ui ui, float left, float top, float w, float h, String glyph) {
        RectF b = new RectF(left, top, left + w, top + h);
        ui.fill.setShader(null);
        ui.fill.setColor(0x24FFFFFF);
        c.drawRoundRect(b, ui.dp(4f), ui.dp(4f), ui.fill);
        ui.text.setTypeface(ui.medium);
        ui.text.setTextSize(ui.dp(9.5f));
        ui.text.setColor(0xE6FFFFFF);
        ui.text.setTextAlign(Paint.Align.CENTER);
        c.drawText(glyph, b.centerX(), b.centerY() + ui.dp(3.4f), ui.text);
    }

    /** 自绘开关（比"点一下循环"直观，一眼看出开/关）。 */
    private void drawSwitch(Canvas c, Ui ui, float left, float top, boolean on) {
        float w = ui.dp(24f), h = ui.dp(12f);
        RectF t = new RectF(left, top, left + w, top + h);
        ui.fill.setShader(null);
        // 无 shader 渐变，用两段纯色保持"1px 边框、无花哨"的风格
        ui.fill.setColor(on ? 0xFF30D158 : 0x33FFFFFF);
        c.drawRoundRect(t, h / 2f, h / 2f, ui.fill);
        float r = h / 2f - ui.dp(1.5f);
        float cx = on ? t.right - h / 2f : t.left + h / 2f;
        ui.fill.setColor(0xFFF2F2F5);
        c.drawCircle(cx, t.centerY(), r, ui.fill);
    }

    private void drawDropdown(Canvas c, Ui ui, Row r) {
        float rad = ui.dp(7f);
        ui.softShadow(c, dropRect, rad, 10f, 4f, 10);
        ui.fill.setShader(null);
        ui.fill.setColor(0xF71C1C21);
        c.drawRoundRect(dropRect, rad, rad, ui.fill);
        ui.stroke.setStrokeWidth(1f);
        ui.stroke.setColor(0x33FFFFFF);
        c.drawRoundRect(dropRect, rad, rad, ui.stroke);
        float y = dropRect.top + ui.dp(3f);
        for (int i = 0; i < r.opts.length; i++) {
            boolean sel = i == r.selected;
            if (sel) {
                ui.fill.setShader(null);
                ui.fill.setColor(0x2A8ECDFF);
                c.drawRoundRect(new RectF(dropRect.left + ui.dp(3f), y,
                        dropRect.right - ui.dp(3f), y + ui.dp(ROW_H_DP)),
                        ui.dp(4f), ui.dp(4f), ui.fill);
            }
            ui.text.setTypeface(sel ? ui.medium : ui.regular);
            ui.text.setTextSize(ui.dp(8.6f));
            ui.text.setColor(sel ? 0xFF8ECDFF : 0xCCFFFFFF);
            ui.text.setTextAlign(Paint.Align.LEFT);
            c.drawText(r.opts[i], dropRect.left + ui.dp(10f),
                    y + ui.dp(ROW_H_DP) / 2f + ui.dp(3.1f), ui.text);
            y += ui.dp(ROW_H_DP);
        }
        ui.text.setTextAlign(Paint.Align.LEFT);
    }
}