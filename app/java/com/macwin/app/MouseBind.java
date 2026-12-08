package com.macwin.app;

/**
 * mouse-bind 策略层：非左键到底是"转发给 guest"还是"当导航快捷键"。
 *
 * <p>语义照抄 Qt 版 {@code androdesk/src/GuestWindow.cpp:bindingFor()}（原版抄 scrcpy），
 * 这里只做**纯函数**：没有 IO、不碰 Android API，方便按参数组合对账/复查。
 *
 * <ul>
 *   <li>右键：完全由「右键行为」设置决定（返回 / 穿透），**不看 Shift** ——
 *       用户要的是两个明确选项，Shift 再插一杠会让选项失效。</li>
 *   <li>中键 / 侧键：保持 scrcpy 的 bhsn + Shift 反转：
 *       触摸/注入鼠标档默认绑成导航键（Shift 才转发给 App），
 *       真鼠标档反过来默认全转发（Shift 才绑）。</li>
 * </ul>
 *
 * <p>按钮位用 MotionEvent 常量（{@code BUTTON_PRIMARY=1 SECONDARY=2 TERTIARY=4
 * BACK=8 FORWARD=16}），与 HID 鼠标报告里的位图同值，所以一个 int 可以直接给
 * {@code injectMouseUhid}。
 */
final class MouseBind {

    /** 落地动作：转发给 App / 返回 / 桌面 / 最近任务 / 通知栏。 */
    enum Bind { CLICK, BACK, HOME, APP_SWITCH, NOTIF }

    static final int BTN_PRIMARY = 1;
    static final int BTN_SECONDARY = 2;
    static final int BTN_TERTIARY = 4;
    static final int BTN_BACK = 8;
    static final int BTN_FORWARD = 16;

    /** 右键行为（数值即 app_cfg 第 7 列的持久化值）。 */
    static final int RIGHT_BACK = 0;
    static final int RIGHT_PASSTHROUGH = 1;

    private MouseBind() {
    }

    /**
     * @param mouseMode 0=触摸 1=注入鼠标 2=真鼠标(uhid)
     * @param button    MotionEvent/HID 的按钮位（只看非左键）
     * @param shift     Shift 是否按下（反转"绑还是转发"）
     * @param rightClick {@link #RIGHT_BACK} / {@link #RIGHT_PASSTHROUGH}
     */
    static Bind bind(int mouseMode, int button, boolean shift, int rightClick) {
        if ((button & BTN_SECONDARY) != 0) {
            // 右键只看设置，不看 Shift（见类注释）
            return rightClick == RIGHT_PASSTHROUGH ? Bind.CLICK : Bind.BACK;
        }
        Bind bound;
        if ((button & BTN_TERTIARY) != 0) {
            bound = Bind.HOME;                  // h
        } else if ((button & BTN_BACK) != 0) {
            bound = Bind.APP_SWITCH;            // s
        } else if ((button & BTN_FORWARD) != 0) {
            bound = Bind.NOTIF;                 // n
        } else {
            return Bind.CLICK;                  // 左键恒转发（scrcpy 同）
        }
        // 触摸/注入鼠标档：默认 bhsn，Shift 才转发；真鼠标档：默认全转发(++++)，Shift 才绑。
        boolean useBind = (mouseMode != 2) != shift;
        return useBind ? bound : Bind.CLICK;
    }

    /** 绑定对应的 KEYCODE；CLICK/NOTIF 没有按键（0）。 */
    static int keycode(Bind b) {
        switch (b) {
            case BACK:
                return android.view.KeyEvent.KEYCODE_BACK;
            case HOME:
                return android.view.KeyEvent.KEYCODE_HOME;
            case APP_SWITCH:
                return android.view.KeyEvent.KEYCODE_APP_SWITCH;
            default:
                return 0;
        }
    }

    /** 配置/日志用的中文档名。 */
    static String mouseModeName(int mode) {
        switch (mode) {
            case 1:
                return "注入鼠标";
            case 2:
                return "真鼠标(uhid)";
            default:
                return "触摸";
        }
    }
}
