package com.macwin.app;

import android.graphics.Bitmap;
import android.graphics.RectF;

/** 桌面快捷图标（Windows 风格：网格排列、可拖拽重排、点击快速启动）。 */
final class DeskIcon {

    /** 动作类型 */
    static final int ACT_START = 0;    // 打开开始磁贴页面（我的电脑）
    static final int ACT_BUILTIN = 1;  // 打开内置窗口（视频/系统信息），用 kind 区分
    static final int ACT_APP = 2;      // 启动某个 App（pkg/activity）

    final String label;
    final String pkg;                  // ACT_APP 时有效；builtin 用 "builtin:video"/"builtin:info"
    final String activity;
    final Bitmap icon;                 // 可为 null（用 accent + 首字代替）
    final int accent;
    final int kind;                    // ACT_*；ACT_BUILTIN 时同时是 MacWindow.KIND_*
    final boolean isStart;             // 「我的电脑」

    int col = -1, row = -1;            // 旧版网格位置（仅用于兼容读取；新版用自由坐标）
    /**
     * **自由摆放**（Windows 桌面逻辑）：图标左上角的屏幕坐标，单位 px。
     * {@code NaN} = 还没摆过 → 布局时按默认网格给一个初始位置。
     * 拖动落点就是这里，不做对齐、不顺移别的图标。
     */
    float freeX = Float.NaN, freeY = Float.NaN;
    final RectF rect = new RectF();    // 绘制/命中区域（每帧 layout 写入）

    DeskIcon(String label, String pkg, String activity, Bitmap icon,
             int accent, int kind, boolean isStart) {
        this.label = label;
        this.pkg = pkg;
        this.activity = activity;
        this.icon = icon;
        this.accent = accent;
        this.kind = kind;
        this.isStart = isStart;
    }

    String key() {
        return isStart ? "start" : (pkg + "|" + (activity == null ? "" : activity));
    }
}
