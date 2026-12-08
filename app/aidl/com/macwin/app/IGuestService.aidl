package com.macwin.app;

import android.view.Surface;
import com.macwin.app.IGuestCallback;

/**
 * App 进程 ↔ shell uid UserService 的控制面。
 *
 * 只有控制命令；画面走 setSurface 传过去的 Surface（VD 直接渲染进 App 的 TextureView），
 * 不再有 ImageReader/JPEG/TCP。
 */
interface IGuestService {
    /** 建一块 TRUSTED 虚拟屏并挂上 surface（可为 null，之后再 setSurface）。返回 displayId，失败 -1。 */
    int createDisplay(int id, int w, int h, int dpi, String pkg, String activity, in Surface surface);

    /** 换输出 Surface。服务端持有该引用直到 clearSurface/destroy。 */
    void setSurface(int id, in Surface surface);

    /** 先 setSurface(null) 再释放服务端持有的 Surface 引用。 */
    void clearSurface(int id);

    /** 释放虚拟屏和 Surface 引用。 */
    void destroy(int id);

    /**
     * 在不销毁虚拟屏的前提下改变尺寸/密度（VirtualDisplay.resize）。
     * 失败返回 false，调用方保持旧几何。绝不 fallback 到 destroy+create ——
     * PUBLIC 屏 release 会把 task 迁到主屏（App 跳到手机上）。
     */
    boolean resize(int id, int w, int h, int dpi);

    /**
     * 把 App 启动到这块屏。
     *
     * @param userId 应用所在 Android 用户；**应用分身**在独立用户里（如 ColorOS 的 999），
     *               同一个包名要用 {@code am start --user <id>} 才能启动那一份。0 = 机主。
     */
    void launch(int id, String pkg, String activity, int userId);

    /** action: 0=DOWN 1=MOVE 2=UP */
    boolean injectTouch(int id, int action, float x, float y, long downTime);

    /**
     * 多指触摸（双指缩放/多指手势）。
     *
     * <p>为什么不复用 injectTouch：MotionEvent 的多指语义要求**一次事件带全部指针**，
     * 并且用 actionIndex 指明"是哪个指针变了"。所以这里把整组指针一起传过来。
     *
     * @param action      0=DOWN 1=MOVE 2=UP 3=POINTER_DOWN 4=POINTER_UP
     * @param actionIndex 变化指针在数组里的下标（action=3/4 时有效）
     * @param pointerIds  各指针 id（沿用宿主 MotionEvent 的 getPointerId）
     */
    boolean injectTouchMulti(int id, int action, int actionIndex,
                            in int[] pointerIds, in float[] xs, in float[] ys, long downTime);

    /** action: 0=DOWN 1=UP。优先走 uhid 真键盘（见 setKeyMode），不可用则退回注入。 */
    boolean injectKey(int id, int action, int keyCode, int meta);

    /**
     * 鼠标语义（全局，进程级）：scrcpy / mouse / touch。
     * 见 InputInjector.mouse() 的 scheme 注释；宿主面板「鼠标语义」这个开关就是调它。
     */
    void setMouseScheme(int id, String scheme);

    /**
     * 键盘注入通道：0=注入（默认）1=uhid 真键盘。per-app。
     *
     * <p>为什么做成开关：真键盘不弹全屏软键盘、组合键与实机一致，但在个别 App 里
     * 可能想要旧的注入行为，需要能单独回退。设备侧不调用时默认真键盘可用就用。
     */
    boolean setKeyMode(int id, int mode);

    /**
     * uhid 真鼠标：相对位移 + HID 按钮位图（left=1 right=2 middle=4 x1=8 x2=16）。
     *
     * <p>与 {@link #injectMouse} 的区别：这条走 /dev/uhid，系统看到的是「外接鼠标」，
     * 位移是**相对增量**（不是绝对坐标），computergame/桌面类 App 的体验才正确。
     *
     * @return false = 该屏没有可用的 uhid 鼠标（调用方退回 injectMouse）
     */
    boolean injectMouseUhid(int id, int buttons, float dx, float dy, float vscroll, float hscroll);

    /** uhid 诊断：回 "kb=.. mouse=.. port=.. assoc=.. writes=.. errs=.. node=.. mnode=.. leds=.."。 */
    String uhidDiag(int id);

    /** 展开/收起通知栏（鼠标第 5 键绑定用；等价 Qt 的 NOTIF）。 */
    void notif(int id);

    /**
     * 真正的**鼠标**事件注入（与 injectTouch 是两条独立通道）。
     *
     * <p>为什么需要：手机 App 一般按触摸做手势识别，但浏览器/桌面/游戏等在有鼠标时体验完全不同
     * （悬停高亮、滚轮、右键菜单、多键位）。所以做成 per-app 开关，默认仍走 injectTouch。
     *
     * @param action 0=hover 1=down 2=up 3=move(按住拖动) 4=scroll(滚轮)
     * @param buttonState MotionEvent.BUTTON_* 位掩码（1=左 2=右 4=中）
     * @param vscroll/hscroll 仅 action=4 有意义，其它传 0
     */
    boolean injectMouse(int id, int action, float x, float y,
                        int buttonState, int meta, float vscroll, float hscroll);

    void registerCallback(IGuestCallback callback);

    void unregisterCallback(IGuestCallback callback);
}