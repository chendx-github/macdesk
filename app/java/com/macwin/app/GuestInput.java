package com.macwin.app;

/**
 * guest 输入注入的公共能力。两种传输各有一个实现，{@link VirtualAppDisplay} 只认这个接口：
 *
 * <ul>
 *   <li>{@link GuestMirror} —— shell 侧 TCP 服务（{@code frame_transport=image_reader} 回滚分支）</li>
 *   <li>{@link SurfaceMirror} —— AIDL 控制面 {@link GuestServiceClient}（V5 默认）</li>
 * </ul>
 *
 * <p>坐标一律是该窗口**虚拟屏像素**（不再固定 720×1280：VD 尺寸跟着窗口走），槽位换算由 VirtualAppDisplay 负责。
 *
 * <p>public 是跨包实现的必要声明：远端后端 {@code com.macwin.app.remote.RemoteSession} 在另一个包里
 * 实现同一个接缝（R5）。接口方法本来就隐式 public，所以这只是可见性，没有语义变化。
 */
public interface GuestInput {

    /** 合成一次点击（没有真实按下时长可用时）。 */
    void tap(float x, float y);

    /** 合成一次滑动。 */
    void swipe(float x1, float y1, float x2, float y2, int durMs);

    /** 真实手指/鼠标拖动：action 0=down 1=move 2=up。 */
    void touch(int action, float x, float y, long downTime);

    /**
     * 多指触摸：一次事件带全部指针（双指缩放等）。
     *
     * @param action 0=DOWN 1=MOVE 2=UP 3=POINTER_DOWN 4=POINTER_UP
     * @param actionIndex 变化指针的下标（action 3/4 有效）
     */
    void touchMulti(int action, int actionIndex, int[] pointerIds,
                    float[] xs, float[] ys, long downTime);

    /** action: 0=hover 1=down 2=up 3=move 4=scroll（滚轮）。 */
    void mouse(int action, float x, float y, int buttonState, int meta,
               float vscroll, float hscroll);

    void key(int code);

    /** action: 0=DOWN 1=UP（带修饰键）。 */
    void keyInject(int action, int keyCode, int meta);

    /** 运行中切换注入模式（异步直通 / 同步等待）。 */
    void sendAsync(boolean async);

    /**
     * 切换「真鼠标直通」：true 时 {@link #mouse} 的事件按**鼠标**注入（悬停/滚轮/右键都发），
     * false（默认）时降级成触摸语义（按下=触摸 DOWN，滚轮用一次合成滑动近似）。
     *
     * <p>per-app 开关，见设置面板「输入方式」。
     */
    void setMousePassthrough(boolean on);

    /**
     * uhid 真鼠标：**相对位移** + HID 按钮位图（left=1 right=2 middle=4 x1=8 x2=16），
     * 滚轮走 HID Wheel/AC Pan（正值 = 向上/向右）。只在「真鼠标(uhid)」档用。
     *
     * <p>服务端没有 uhid 鼠标时 {@code injectMouseUhid} 返回 false，实现方必须**退回**
     * {@link #mouse} 的绝对坐标注入（否则这一档完全没有鼠标）。
     */
    void mouseUhid(int buttons, float dx, float dy, float vscroll, float hscroll);

    /** 键盘通道：0=注入（默认）1=uhid 真键盘。per-app，见设置面板「键盘」。 */
    void setKeyMode(int mode);

    /** 鼠标语义：scrcpy（默认，左键=手指）/ mouse（全真鼠标）/ touch（全触摸）。进程级。 */
    void setMouseScheme(String scheme);

    /** 展开通知栏（鼠标第 5 键绑定用，等价 Qt 的 NOTIF）。 */
    void notif();

    void relaunch();

    void stopApp();
}