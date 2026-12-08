package com.macwin.app.server;

import android.os.HandlerThread;
import android.os.MessageQueue;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import java.io.FileDescriptor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;

/**
 * 每块虚拟屏一套**真正的 HID 设备**（/dev/uhid）：键盘 id=1 + 鼠标 id=2，
 * 对应 scrcpy 的 `--keyboard=uhid` / `--mouse=uhid`。结构照抄 scrcpy 的 UhidManager：
 *
 *  · 一个 Uhid 实例 = 一块屏 = 一个 phys 端口串（`macdesk:<pid>:<displayId>`）；
 *  · 两个 fd 共用一个“设备生命周期”：**第一个设备建立后**才
 *    `addUniqueIdAssociationByPort(port, displayUniqueId)`，**最后一个设备关闭时** remove；
 *  · 打开 fd 后必须注册 FD 监听去读内核发过来的 `UHID_OUTPUT`（键盘 LED），
 *    scrcpy 就是这么做的；不读的话内核那条输出队列会一直堆事件。
 *
 * 为什么必须按端口绑显示屏（API 35+）：
 *   uhid 设备是**全局**输入设备，不绑的话按键会走“当前聚焦的屏”（通常是手机主屏），
 *   我们有多个虚拟屏窗口，必须把这个设备绑到本窗口那块屏。绑不上就不启用，退回注入方式。
 *
 * ★ 为什么以前“设备建起来了但按键不生效”（实测根因，2026-11-24）：
 *   光有 addUniqueIdAssociationByPort 还不够。InputDevice.cpp 里有一条：
 *     “device is associated with a specific display but there is no associated DisplayViewport
 *       → don't enable the device”
 *   DisplayViewport 只有 `DisplayDeviceInfo.touch == TOUCH_VIRTUAL` 的显示器才会生成
 *   （DisplayManagerService.getViewportType），而虚拟屏不给
 *   `VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH` 时 touch=NONE → 没有 viewport →
 *   InputReader 把设备标成 Enabled:false → 内核事件读都不读（所以 getevent 看得到、
 *   App 收不到）。修法在 GuestUserService.GuestScreen.create() 的 flags 里补 SUPPORTS_TOUCH
 *   （scrcpy 也设了这一位；回滚开关 debug.macdesk.vd_no_supports_touch）。
 */
public final class Uhid {

    private static final String TAG = "MacDeskSvc";

    // Linux: include/uapi/linux/uhid.h
    private static final int UHID_OUTPUT = 6;
    private static final int UHID_CREATE2 = 11;
    private static final int UHID_INPUT2 = 12;
    /** sizeof(struct uhid_event)，读 fd 时按这个大小收 */
    private static final int SIZE_OF_UHID_EVENT = 4380;

    // Linux: include/uapi/linux/input.h
    private static final short BUS_VIRTUAL = 0x06;

    /** 键盘/鼠标的 HID id（scrcpy 的 SC_HID_ID_KEYBOARD / SC_HID_ID_MOUSE） */
    private static final int ID_KEYBOARD = 1;
    private static final int ID_MOUSE = 2;

    /** 报告描述符里 Key Codes 的上界 0x65（AT-101 键盘最后一个键 = Application） */
    private static final int HID_KEYS = 0x66;
    /** USB HID 规定 boot keyboard 一次最多报 6 个键 */
    private static final int MAX_KEYS = 6;
    /** 超过 6 键时报告的特殊码：ErrorRollOver（"幻影状态"） */
    private static final int ERROR_ROLL_OVER = 0x01;

    /** USB HID Usage Tables §B.1（boot keyboard）报告描述符，与 scrcpy 逐字节一致。 */
    private static final int[] KB_DESC_I = {
            0x05, 0x01,        // Usage Page (Generic Desktop)
            0x09, 0x06,        // Usage (Keyboard)
            0xA1, 0x01,        // Collection (Application)
            0x05, 0x07,        //   Usage Page (Key Codes)
            0x19, 0xE0,        //   Usage Minimum (224)
            0x29, 0xE7,        //   Usage Maximum (231)
            0x15, 0x00,        //   Logical Minimum (0)
            0x25, 0x01,        //   Logical Maximum (1)
            0x75, 0x01,        //   Report Size (1)
            0x95, 0x08,        //   Report Count (8)
            0x81, 0x02,        //   Input (Data,Var,Abs) 修饰键字节
            0x75, 0x08,        //   Report Size (8)
            0x95, 0x01,        //   Report Count (1)
            0x81, 0x01,        //   Input (Const) 保留字节
            0x05, 0x08,        //   Usage Page (LEDs)
            0x19, 0x01,        //   Usage Minimum (1)
            0x29, 0x05,        //   Usage Maximum (5)
            0x75, 0x01,        //   Report Size (1)
            0x95, 0x05,        //   Report Count (5)
            0x91, 0x02,        //   Output (Data,Var,Abs) LED 状态（内核会用 UHID_OUTPUT 回给我们）
            0x75, 0x03,        //   Report Size (3)
            0x95, 0x01,        //   Report Count (1)
            0x91, 0x01,        //   Output (Const) 补齐
            0x05, 0x07,        //   Usage Page (Key Codes)
            0x19, 0x00,        //   Usage Minimum (0)
            0x29, 0x65,        //   Usage Maximum (101)
            0x15, 0x00,        //   Logical Minimum (0)
            0x25, 0x65,        //   Logical Maximum (101)
            0x75, 0x08,        //   Report Size (8)
            0x95, 0x06,        //   Report Count (6)
            0x81, 0x00,        //   Input (Data,Array) 按键（最多 6 键）
            0xC0               // End Collection
    };

    /** HID 1.1 附录 E.10（鼠标）报告描述符 + Consumer AC Pan，与 scrcpy 一致。 */
    private static final int[] MOUSE_DESC_I = {
            0x05, 0x01,        // Usage Page (Generic Desktop)
            0x09, 0x02,        // Usage (Mouse)
            0xA1, 0x01,        // Collection (Application)
            0x09, 0x01,        //   Usage (Pointer)
            0xA1, 0x00,        //   Collection (Physical)
            0x05, 0x09,        //     Usage Page (Buttons)
            0x19, 0x01,        //     Usage Minimum (1)
            0x29, 0x05,        //     Usage Maximum (5)
            0x15, 0x00,        //     Logical Minimum (0)
            0x25, 0x01,        //     Logical Maximum (1)
            0x95, 0x05,        //     Report Count (5)
            0x75, 0x01,        //     Report Size (1)
            0x81, 0x02,        //     Input (Data,Var,Abs) 5 个按钮位
            0x95, 0x01,        //     Report Count (1)
            0x75, 0x03,        //     Report Size (3)
            0x81, 0x01,        //     Input (Const) 3 位补齐
            0x05, 0x01,        //     Usage Page (Generic Desktop)
            0x09, 0x30,        //     Usage (X)
            0x09, 0x31,        //     Usage (Y)
            0x09, 0x38,        //     Usage (Wheel)
            0x15, 0x81,        //     Logical Minimum (-127)
            0x25, 0x7F,        //     Logical Maximum (127)
            0x75, 0x08,        //     Report Size (8)
            0x95, 0x03,        //     Report Count (3)
            0x81, 0x06,        //     Input (Data,Var,Rel) X/Y/Wheel
            0x05, 0x0C,        //     Usage Page (Consumer)
            0x0A, 0x38, 0x02,  //     Usage (AC Pan)
            0x15, 0x81,        //     Logical Minimum (-127)
            0x25, 0x7F,        //     Logical Maximum (127)
            0x75, 0x08,        //     Report Size (8)
            0x95, 0x01,        //     Report Count (1)
            0x81, 0x06,        //     Input (Data,Var,Rel) 横向滚动
            0xC0,              //   End Collection
            0xC0               // End Collection
    };

    private static final byte[] KB_DESC = toBytes(KB_DESC_I);
    private static final byte[] MOUSE_DESC = toBytes(MOUSE_DESC_I);

    private static byte[] toBytes(int[] src) {
        byte[] out = new byte[src.length];
        for (int i = 0; i < src.length; i++) out[i] = (byte) src[i];
        return out;
    }

    /** displayId → 这块屏的那一套 HID 设备 */
    private static final HashMap<Integer, Uhid> BY_DISPLAY = new HashMap<>();
    /** 被用户设成"注入键盘"的屏：就算建了 uhid 也不许用（每个 App 可单独选） */
    private static final HashSet<Integer> INJECT_ONLY = new HashSet<>();

    private final int displayId;
    private final String uniqueId;      // Display#getUniqueId()，绑屏用
    private final String port;          // phys，系统范围内唯一
    private FileDescriptor kbFd;
    private FileDescriptor mouseFd;
    private String kbName;
    private String mouseName;
    private boolean associated;         // uniqueId→port 关联是否已登记
    private int writes;                 // 成功写入的报告数（诊断用）
    private int errs;                   // 失败计数（写失败/读失败，诊断用）

    private HandlerThread ioThread;
    private MessageQueue queue;
    private final ByteBuffer rbuf =
            ByteBuffer.allocate(SIZE_OF_UHID_EVENT).order(ByteOrder.nativeOrder());

    // ---- 键盘状态（照 scrcpy 的 struct sc_hid_keyboard）
    /** 按 HID usage 索引的按下状态：每次事件重算报告，不维护 6 键顺序 */
    private final boolean[] keys = new boolean[HID_KEYS];
    /** 修饰键位图（1 << (usage-0xE0)），由按下/抬起分别置位 */
    private int mods;
    /** 内核回给我们的 LED 字节（1=NumLock 2=CapsLock 4=ScrollLock）：真机状态，仅用于同步显示/日志 */
    private int leds = -1;

    // ---- 鼠标状态（照 scrcpy 的 struct sc_hid_mouse）
    /** 滚轮残差：小数部分留到下次，避免"慢慢滚永远发不出去" */
    private float residualV;
    private float residualH;

    private Uhid(int displayId, String uniqueId) {
        this.displayId = displayId;
        this.uniqueId = uniqueId;
        this.port = "macdesk:" + android.os.Process.myPid() + ":" + displayId;
    }

    // ------------------------------------------------------------ 对外接口

    public static void setInjectOnly(int displayId, boolean on) {
        synchronized (INJECT_ONLY) {
            if (on) INJECT_ONLY.add(displayId);
            else INJECT_ONLY.remove(displayId);
        }
        Log.i(TAG, "输入模式 display=" + displayId + " 键盘=" + (on ? "注入" : "真键盘(uhid)"));
    }

    /**
     * 给一块虚拟屏建 HID 键盘。
     *
     * @param uniqueId 该显示屏的 Display#getUniqueId()，用于把设备绑到这块屏
     * @return true = 可用（之后的按键走这里）；false = 不可用（调用方继续用注入方式）
     */
    public static boolean createKeyboard(int displayId, String uniqueId, String name) {
        if (!supported(displayId)) return false;
        Uhid u = obtain(displayId, uniqueId);
        if (u == null) return false;
        return u.open(ID_KEYBOARD, name);
    }

    /**
     * 给一块虚拟屏建 HID 鼠标（相对位移 + 5 键 + 双向滚轮）。语义同 createKeyboard。
     *
     * <p>★ 2026-12-01 起**默认不建**（{@code debug.macdesk.uhid_mouse} 默认 0）。实测（emulator-5554,
     * API 36）三条结论：① HID 写入正常（getevent 看得到 BTN_MOUSE/REL_X/REL_Y）；② 按端口绑屏
     * 也成功（dumpsys input: AssociatedDisplayUniqueIdByPort=…MacDeskGuest3、Enabled=true）；
     * ③ 但**系统一个事件都不分发给虚拟屏里的 App**（探针 0 事件、InputDispatcher 无日志）。
     * 另外它是**全局相对指针**：窗口化虚拟屏不知道自己光标在哪，点不到指定坐标；而
     * requestPointerCapture 对 uhid 设备一律失败（InputReader: "device is not in MODE_POINTER"），
     * 所以"独占"也无从谈起。结论：**窗口化 VD 用注入通道（绝对定位）才对**，
     * uhid 只保留键盘（那一半工作正常）。要走 uhid 鼠标必须显式打开：
     *   adb shell setprop debug.macdesk.uhid_mouse 1
     */
    public static boolean createMouse(int displayId, String uniqueId, String name) {
        // 2026-12-01 二次结论：用户实测 **uhid 真鼠标这一档全功能可用**（点击/拖动/hover 都正常），
        // 而注入通道的左键拖动有 App 兼容问题。所以恢复默认启用；要关掉：
        //   adb shell setprop debug.macdesk.uhid_mouse 0
        // （仍保留 mouseAvailable() 的"必须已绑屏"判定 —— 绑不上就退回注入，避免跑到别的界面）
        if (sysPropInt("debug.macdesk.uhid_mouse", 1) == 0) {
            Log.i(TAG, "uhid 鼠标跳过 display=" + displayId
                    + "（debug.macdesk.uhid_mouse=0 手动关闭）");
            return false;
        }
        if (!supported(displayId)) return false;
        Uhid u = obtain(displayId, uniqueId);
        if (u == null) return false;
        return u.open(ID_MOUSE, name);
    }

    public static boolean keyboardAvailable(int displayId) {
        Uhid u = get(displayId);
        return u != null && u.kbFd != null;
    }

    public static boolean mouseAvailable(int displayId) {
        Uhid u = get(displayId);
        if (u == null || u.mouseFd == null) return false;
        // ★ 必须已经按端口绑到本窗口的虚拟屏，否则 uhid 是**全局相对指针**：
        //   事件会落到"当前聚焦的屏"（通常手机主屏），表现为"鼠标跑到外面操作别的界面，
        //   而本窗口完全没反应"。绑不上就返回 false，调用方自动退回 injectMouse（绝对定位、
        //   能精确点到指定坐标），这才是窗口化虚拟屏该用的通道。
        if (!u.associated) {
            Log.w(TAG, "uhid 鼠标未绑屏 display=" + displayId + "（退回注入通道） diag=" + diag(displayId));
            return false;
        }
        return true;
    }

    /**
     * 走 uhid 发一个按键。
     *
     * @param repeat 主机的重复计数；**uhid 路径一律忽略**（USB HID 的重复由 Android 侧生成，
     *               我们再发一次就成了"连击"）。返回 true 表示"已处理"，调用方不要再注入。
     * @return false = 这个键没有 HID usage（返回键/音量键这类），或这块屏没 uhid 键盘、
     *         或用户选了注入模式 → 调用方要退回 injectInputEvent。
     */
    public static boolean key(int displayId, int keyCode, int action, int repeat) {
        // 运行时开关：setprop debug.macdesk.uhid 0 立刻退回注入方式（无需重启服务/重装）
        if (sysPropInt("debug.macdesk.uhid", 1) == 0) return false;
        synchronized (INJECT_ONLY) {
            if (INJECT_ONLY.contains(displayId)) return false;   // 这个 App 选的是注入
        }
        Uhid u = get(displayId);
        if (u == null || u.kbFd == null) return false;
        int usage = hidUsage(keyCode);
        if (usage == 0) return false;
        if (repeat > 0) return true;      // 重复键：吃掉，不重复发报告
        return u.keyReport(usage, action == 0);
    }

    /** 鼠标相对位移 + 当前按钮位图（HID 位：left=1 right=2 middle=4 x1=8 x2=16）。 */
    public static boolean mouseMotion(int displayId, int buttons, float dx, float dy) {
        Uhid u = get(displayId);
        if (u == null || u.mouseFd == null) return false;
        return u.mouseReport(buttons, dx, dy);
    }

    /**
     * 鼠标滚轮。正数 = 向上/向右（HID Wheel / AC Pan 约定）。
     * 不足一格的部分累积到下一次（scrcpy 的 consume_scroll_integer）。
     *
     * @return true = 已处理（含"残差还不够一格、本次不发"）
     */
    public static boolean mouseScroll(int displayId, float vscroll, float hscroll) {
        Uhid u = get(displayId);
        if (u == null || u.mouseFd == null) return false;
        return u.scrollReport(vscroll, hscroll);
    }

    public static void release(int displayId) {
        Uhid u;
        synchronized (BY_DISPLAY) {
            u = BY_DISPLAY.remove(displayId);
        }
        // displayId 会被系统回收再分配：不清掉的话新屏会莫名其妙一直走注入
        synchronized (INJECT_ONLY) {
            INJECT_ONLY.remove(displayId);
        }
        if (u != null) u.close();
    }

    /** 给 `uhidDiag` 用：一行 key=value，便于 grep 和主机日志对照。 */
    public static String diag(int displayId) {
        Uhid u = get(displayId);
        if (u == null) {
            return "kb=0 mouse=0 port=- assoc=0 writes=0 errs=0 node=- mnode=- leds=-1";
        }
        synchronized (u) {
            return "kb=" + (u.kbFd != null ? 1 : 0)
                    + " mouse=" + (u.mouseFd != null ? 1 : 0)
                    + " port=" + u.port
                    + " assoc=" + (u.associated ? 1 : 0)
                    + " writes=" + u.writes
                    + " errs=" + u.errs
                    + " node=" + nodeOf(u.kbName)
                    + " mnode=" + nodeOf(u.mouseName)
                    + " leds=" + u.leds;
        }
    }

    // ------------------------------------------------------------ 建/关设备

    private static boolean supported(int displayId) {
        // A/B 开关：出问题可以 `setprop debug.macdesk.uhid 0` 立刻退回注入方式（不用重编）
        if (sysPropInt("debug.macdesk.uhid", 1) == 0) return false;
        // Android 15 起才有按端口绑定显示屏的接口；更低版本绑不上会串屏，所以直接不启用
        if (android.os.Build.VERSION.SDK_INT < 35) {
            Log.i(TAG, "uhid 跳过（API " + android.os.Build.VERSION.SDK_INT
                    + " < 35，无法把设备绑定到指定显示屏）");
            return false;
        }
        return true;
    }

    private static Uhid obtain(int displayId, String uniqueId) {
        if (uniqueId == null || uniqueId.isEmpty()) {
            Log.w(TAG, "uhid 不可用：拿不到显示屏 uniqueId display=" + displayId + "（退回注入）");
            return null;
        }
        synchronized (BY_DISPLAY) {
            Uhid u = BY_DISPLAY.get(displayId);
            if (u == null) {
                u = new Uhid(displayId, uniqueId);
                BY_DISPLAY.put(displayId, u);
            }
            return u;
        }
    }

    private static Uhid get(int displayId) {
        synchronized (BY_DISPLAY) {
            return BY_DISPLAY.get(displayId);
        }
    }

    /** 建一个 uhid 设备（键盘或鼠标）。已经建过就返回 true。 */
    private synchronized boolean open(int id, String name) {
        if (id == ID_KEYBOARD && kbFd != null) return true;
        if (id == ID_MOUSE && mouseFd != null) return true;
        FileDescriptor fd = null;
        boolean firstDevice = kbFd == null && mouseFd == null;
        try {
            // ★ 顺序反过来：**先登记绑屏，再建设备**。
            //   scrcpy 是"设备建立之后"才 addUniqueIdAssociationByPort，那在它那里没问题
            //   （它只按需建一个设备、而且显示早已存在）。但在我们这里会造成一个时序洞：
            //   InputReader 是在**设备出现的那一刻**按端口表决定它归哪块屏的，先建设备后登记，
            //   第一个设备（常见情况就是唯一的 uhid 鼠标）可能没被绑上 →
            //   用户实测「刚进 App 时 uhid 鼠标左键没反应，切换一次键盘通道才好」
            //   （切换等于又建设备/又登记一次，正好补上了那次绑屏）。
            //   所以改成先登记；万一设备建设失败，再把登记撤掉（见下面的 catch）。
            if (firstDevice) {
                if (!addAssociation()) {
                    // 绑不上就干脆不启用（否则事件会落到底下那块屏），调用方退回注入
                    dropIfUnused();
                    Log.w(TAG, "uhid 绑定显示屏失败，不启用 display=" + displayId + " port=" + port);
                    return false;
                }
                associated = true;
            }
            fd = Os.open("/dev/uhid", OsConstants.O_RDWR | OsConstants.O_CLOEXEC, 0);
            byte[] req = buildCreate2(name, port, id == ID_KEYBOARD ? KB_DESC : MOUSE_DESC);
            Os.write(fd, req, 0, req.length);

            registerListener(fd);
            if (id == ID_KEYBOARD) {
                kbFd = fd;
                kbName = name;
            } else {
                mouseFd = fd;
                mouseName = name;
            }
            Log.i(TAG, "uhid " + (id == ID_KEYBOARD ? "键盘" : "鼠标") + "就绪 display=" + displayId
                    + " port=" + port + " assoc=" + (associated ? 1 : 0)
                    + " uniqueId=" + uniqueId + " name=" + name);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "uhid 创建设备失败 display=" + displayId + " dev=" + id + " : "
                    + t.getClass().getSimpleName() + " " + t.getMessage());
            if (fd != null) {
                try {
                    Os.close(fd);
                } catch (Throwable ignore) {
                }
            }
            if (firstDevice && associated) {
                // 登记已经写了、设备却没建成：撤掉，避免"端口表里有、设备不存在"的脏状态
                removeAssociation();
                associated = false;
            }
            dropIfUnused();
            return false;
        }
    }

    private synchronized void close() {
        FileDescriptor kb = kbFd;
        FileDescriptor mouse = mouseFd;
        kbFd = null;
        mouseFd = null;
        if (kb != null) closeFd(kb);
        if (mouse != null) closeFd(mouse);
        // 最后一个设备关掉才解除绑屏（scrcpy 的 UhidManager.close 同款）
        if (associated) {
            removeAssociation();
            associated = false;
        }
        if (ioThread != null) {
            ioThread.quitSafely();
            ioThread = null;
            queue = null;
        }
        Log.i(TAG, "uhid 关闭 display=" + displayId + " port=" + port
                + " writes=" + writes + " errs=" + errs);
    }

    private void closeFd(FileDescriptor fd) {
        try {
            // Linux: 关闭 fd 会让内核自动注销该 uhid 设备（Documentation/hid/uhid.rst）
            Os.close(fd);
        } catch (Throwable ignore) {
        }
    }

    /** 设备没建成（或全关了）就把占位对象从表里去掉，避免诊断里留一个空壳。 */
    private void dropIfUnused() {
        if (kbFd != null || mouseFd != null) return;
        synchronized (BY_DISPLAY) {
            if (BY_DISPLAY.get(displayId) == this) BY_DISPLAY.remove(displayId);
        }
    }

    // ------------------------------------------------------------ 读 UHID_OUTPUT

    /** 注册 FD 监听：内核会把 LED 输出报告写成 UHID_OUTPUT 事件，必须有人读。 */
    private void registerListener(FileDescriptor fd) {
        MessageQueue q = queue();
        if (q == null) return;
        q.addOnFileDescriptorEventListener(fd, MessageQueue.OnFileDescriptorEventListener.EVENT_INPUT,
                (f, events) -> readOutput(f));
    }

    private synchronized MessageQueue queue() {
        if (queue == null) {
            ioThread = new HandlerThread("uhid" + displayId);
            ioThread.start();
            queue = ioThread.getLooper().getQueue();
        }
        return queue;
    }

    /** 返回 EVENT_INPUT 继续监听；0 = 出错，注销（同 scrcpy）。 */
    private int readOutput(FileDescriptor fd) {
        try {
            synchronized (rbuf) {
                rbuf.clear();
                int r = Os.read(fd, rbuf);
                rbuf.flip();
                if (r < 4) return MessageQueue.OnFileDescriptorEventListener.EVENT_INPUT;
                int type = rbuf.getInt();
                if (type == UHID_OUTPUT) {
                    byte[] data = extractOutput(rbuf);
                    if (data != null && data.length > 0 && fd == kbFd) onLedByte(data[0] & 0xFF);
                }
            }
        } catch (Throwable t) {
            synchronized (this) {
                errs++;
                Log.w(TAG, "uhid 读失败 display=" + displayId + " errs=" + errs + " : "
                        + t.getClass().getSimpleName() + " " + t.getMessage());
            }
            return 0;
        }
        return MessageQueue.OnFileDescriptorEventListener.EVENT_INPUT;
    }

    /** 键盘 LED 字节：1=NumLock 2=CapsLock 4=ScrollLock 8=Compose 16=Kana。只在变化时记日志。 */
    private synchronized void onLedByte(int led) {
        if (led == leds) return;
        leds = led;
        Log.i(TAG, "uhid led display=" + displayId + " num=" + ((led & 1) != 0 ? 1 : 0)
                + " caps=" + ((led & 2) != 0 ? 1 : 0)
                + " scroll=" + ((led & 4) != 0 ? 1 : 0));
    }

    /** struct uhid_output_req: __u8 data[4096]; __u16 size; __u8 rtype; */
    private static byte[] extractOutput(ByteBuffer buffer) {
        if (buffer.remaining() < 4099) {
            Log.w(TAG, "uhid 输出报告不完整 remaining=" + buffer.remaining());
            return null;
        }
        int size = buffer.getShort(buffer.position() + 4096) & 0xFFFF;
        if (size > 4096) {
            Log.w(TAG, "uhid 输出报告长度非法 size=" + size);
            return null;
        }
        byte[] data = new byte[size];
        buffer.get(data);
        return data;
    }

    // ------------------------------------------------------------ 写报告

    /** 键盘报告：8 字节 = [0]修饰键 [1]保留 [2..7]最多 6 个 usage。 */
    private synchronized boolean keyReport(int usage, boolean down) {
        if (usage >= HID_KEYS && !(usage >= 0xE0 && usage <= 0xE7)) return false;
        if (usage < HID_KEYS) {
            keys[usage] = down;
        } else {
            final int bit = 1 << (usage - 0xE0);
            if (down) mods |= bit;
            else mods &= ~bit;
        }
        byte[] r = new byte[8];
        r[0] = (byte) mods;                       // [1] 保留恒 0
        int n = 0;
        boolean phantom = false;
        for (int i = 0; i < HID_KEYS; i++) {
            if (!keys[i]) continue;
            if (n >= MAX_KEYS) {
                // USB HID：超过报告数时上报"幻影状态"——6 个 ErrorRollOver（修饰键照常带上）
                phantom = true;
                break;
            }
            r[2 + n++] = (byte) i;
        }
        if (phantom) {
            for (int i = 0; i < MAX_KEYS; i++) r[2 + i] = (byte) ERROR_ROLL_OVER;
        }
        Log.d(TAG, "uhid key display=" + displayId + " usage=0x" + Integer.toHexString(usage)
                + " down=" + (down ? 1 : 0) + " mods=0x" + Integer.toHexString(mods)
                + " n=" + n + " phantom=" + (phantom ? 1 : 0));
        return write(kbFd, r, "kb");
    }

    /** 鼠标报告：5 字节 = [0]按钮位图 [1]dx [2]dy [3]vwheel [4]hwheel。 */
    private synchronized boolean mouseReport(int buttons, float dx, float dy) {
        byte[] r = new byte[5];
        r[0] = (byte) (buttons & 0x1F);
        r[1] = (byte) clampToByte(dx);
        r[2] = (byte) clampToByte(dy);
        return write(mouseFd, r, "mouse");
    }

    private synchronized boolean scrollReport(float vscroll, float hscroll) {
        residualV += vscroll;
        residualH += hscroll;
        float v = Math.max(-127f, Math.min(127f, residualV));
        int iv = (int) v;                       // 向 0 截断：小数部分是"还没滚够一格"，留到下次
        residualV = v - iv;
        float h = Math.max(-127f, Math.min(127f, residualH));
        int ih = (int) h;
        residualH = h - ih;
        if (iv == 0 && ih == 0) return true;    // 攒够一格才发，这次没发不算失败
        byte[] r = new byte[5];
        r[0] = 0;                               // 滚动报告里按钮状态无意义（内核也不看）
        r[3] = (byte) iv;
        r[4] = (byte) ih;
        return write(mouseFd, r, "mouse");
    }

    private static int clampToByte(float v) {
        int i = (int) v;
        return i < -127 ? -127 : (i > 127 ? 127 : i);
    }

    private boolean write(FileDescriptor fd, byte[] report, String dev) {
        if (fd == null) return false;
        try {
            byte[] req = buildInput2(report);
            Os.write(fd, req, 0, req.length);
            writes++;
            return true;
        } catch (Throwable t) {
            errs++;
            // 写失败必须可见（不许静默）：uhidDiag 的 errs 会跟着涨，日志里也能 grep
            Log.w(TAG, "uhid 写失败 display=" + displayId + " dev=" + dev
                    + " errs=" + errs + " : " + t.getClass().getSimpleName() + " " + t.getMessage());
            return false;
        }
    }

    // ------------------------------------------------------------ 协议结构

    /* struct uhid_create2_req 布局（packed）：
     *   uint32 type | uint8 name[128] | uint8 phys[64] | uint8 uniq[64]
     *   uint16 rd_size | uint16 bus | uint32 vendor | uint32 product
     *   uint32 version | uint32 country | uint8 rd_data[...]
     */
    private static byte[] buildCreate2(String name, String phys, byte[] desc) {
        ByteBuffer buf = ByteBuffer.allocate(280 + desc.length).order(ByteOrder.nativeOrder());
        buf.putInt(UHID_CREATE2);
        byte[] nameBytes = (name == null || name.isEmpty() ? "macdesk" : name)
                .getBytes(StandardCharsets.UTF_8);
        buf.put(nameBytes, 0, Math.min(127, nameBytes.length));
        if (phys != null) {
            buf.position(4 + 128);
            byte[] physBytes = phys.getBytes(StandardCharsets.US_ASCII);
            buf.put(physBytes, 0, Math.min(63, physBytes.length));
        }
        buf.position(4 + 256);
        buf.putShort((short) desc.length);
        buf.putShort(BUS_VIRTUAL);      // 不能是 BUS_USB：否则会被当成真 USB 设备挂到默认屏
        buf.putInt(0);                  // vendor
        buf.putInt(0);                  // product
        buf.putInt(0);                  // version
        buf.putInt(0);                  // country
        buf.put(desc);
        return buf.array();
    }

    /* struct uhid_input2_req：uint16 size | uint8 data[...] */
    private static byte[] buildInput2(byte[] data) {
        ByteBuffer buf = ByteBuffer.allocate(6 + data.length).order(ByteOrder.nativeOrder());
        buf.putInt(UHID_INPUT2);
        buf.putShort((short) data.length);
        buf.put(data);
        return buf.array();
    }

    // ------------------------------------------------------------ 绑定显示屏

    /** true = 调用成功；false = 失败（调用方决定要不要放弃 uhid）。 */
    private boolean addAssociation() {
        return associate(port, uniqueId, true);
    }

    /**
     * 再有意识地登记一次绑屏（幂等）。
     *
     * <p>用于两个设备都建好之后"二次确认"：{@code addUniqueIdAssociationByPort} 会让
     * InputManagerService 调 {@code mNative.changeUniqueIdAssociation()} 重新按端口匹配，
     * 这样即便某个设备是在端口表登记之前就出现的，也能被重新绑到本窗口这块屏。
     * 这也正是用户实测的有效手段（"切换一次键盘通道就好了"）。
     */
    public static boolean reassociate(int displayId) {
        Uhid u = get(displayId);
        if (u == null || u.uniqueId == null) return false;
        return u.addAssociation();
    }

    private void removeAssociation() {
        associate(port, null, false);
    }

    private static boolean associate(String port, String uniqueId, boolean add) {
        try {
            android.hardware.input.InputManager im =
                    (android.hardware.input.InputManager) GuestUserService.shellCtx
                            .getSystemService(android.content.Context.INPUT_SERVICE);
            java.lang.reflect.Method m = android.hardware.input.InputManager.class
                    .getMethod(add ? "addUniqueIdAssociationByPort"
                                   : "removeUniqueIdAssociationByPort",
                               add ? new Class<?>[]{String.class, String.class}
                                   : new Class<?>[]{String.class});
            if (add) m.invoke(im, port, uniqueId);
            else m.invoke(im, port);
            return true;
        } catch (Throwable t) {
            Throwable c = (t instanceof java.lang.reflect.InvocationTargetException
                           && t.getCause() != null) ? t.getCause() : t;
            Log.w(TAG, "uhid 关联显示屏失败 port=" + port + " add=" + add + " : "
                    + c.getClass().getSimpleName() + " " + c.getMessage());
            return false;
        }
    }

    // ------------------------------------------------------------ 诊断辅助

    /**
     * 从 `getevent -pl` 的输出里按 name 找 evdev 节点号（uhidDiag 的 node= 用）。
     *
     * 为什么不用 /sys/class/input/eventN/device/name：shell 域被 SELinux 挡住
     * （实测 Permission denied，/proc/bus/input/devices 也一样），只能走 getevent。
     */
    private static String nodeOf(String name) {
        if (name == null) return "-";
        try {
            ProcessBuilder pb = new ProcessBuilder("/system/bin/getevent", "-pl");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()));
            String dev = null;
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.startsWith("add device")) {
                    int i = line.indexOf("/dev/input/");
                    dev = i >= 0 ? line.substring(i + "/dev/input/".length()) : null;
                } else if (line.startsWith("name:") && dev != null) {
                    String n = line.substring(5).trim();
                    if (n.length() >= 2 && n.startsWith("\"") && n.endsWith("\"")) {
                        n = n.substring(1, n.length() - 1);
                    }
                    if (n.equals(name)) {
                        p.destroy();
                        return dev;
                    }
                }
            }
            p.waitFor();
        } catch (Throwable ignore) {
        }
        return "-";
    }

    private static int sysPropInt(String key, int def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getDeclaredMethod("get", String.class, String.class);
            return Integer.parseInt(String.valueOf(get.invoke(null, key, String.valueOf(def))));
        } catch (Throwable t) {
            return def;
        }
    }

    // ------------------------------------------------------------ Android KEYCODE → HID usage

    /**
     * Android KEYCODE → USB HID usage（Keyboard/Keypad page 0x07）。
     * 返回 0 = 没有对应 HID 键（返回键、音量键、媒体键这类），调用方走注入。
     */
    public static int hidUsage(int code) {
        // 字母：KEYCODE_A(29)…Z(54) → 0x04…0x1D
        if (code >= 29 && code <= 54) return 0x04 + (code - 29);
        // 数字：KEYCODE_1(8)…9(16) → 0x1E…0x26；KEYCODE_0(7) → 0x27
        if (code >= 8 && code <= 16) return 0x1E + (code - 8);
        if (code == 7) return 0x27;
        // 功能键：KEYCODE_F1(131)…F12(142) → 0x3A…0x45
        if (code >= 131 && code <= 142) return 0x3A + (code - 131);
        // 小键盘：KEYCODE_NUMPAD_1(145)…9(153) 不是连续对应，单列
        switch (code) {
            case 144: return 0x62;   // NUMPAD_0
            case 145: return 0x59;   // NUMPAD_1
            case 146: return 0x5A;   // NUMPAD_2
            case 147: return 0x5B;   // NUMPAD_3
            case 148: return 0x5C;   // NUMPAD_4
            case 149: return 0x5D;   // NUMPAD_5
            case 150: return 0x5E;   // NUMPAD_6
            case 151: return 0x5F;   // NUMPAD_7
            case 152: return 0x60;   // NUMPAD_8
            case 153: return 0x61;   // NUMPAD_9
            case 154: return 0x54;   // NUMPAD_DIVIDE
            case 155: return 0x55;   // NUMPAD_MULTIPLY
            case 156: return 0x56;   // NUMPAD_SUBTRACT
            case 157: return 0x57;   // NUMPAD_ADD
            case 158: return 0x63;   // NUMPAD_DOT
            case 160: return 0x58;   // NUMPAD_ENTER
            default: break;
        }
        switch (code) {
            case 66: return 0x28;    // Enter
            case 111: return 0x29;   // Escape
            case 67: return 0x2A;    // Del（退格）
            case 61: return 0x2B;    // Tab
            case 62: return 0x2C;    // Space
            case 69: return 0x2D;    // Minus
            case 70: return 0x2E;    // Equals
            case 71: return 0x2F;    // [
            case 72: return 0x30;    // ]
            case 73: return 0x31;    // Backslash
            case 74: return 0x33;    // ;
            case 75: return 0x34;    // '
            case 68: return 0x35;    // `
            case 55: return 0x36;    // ,
            case 56: return 0x37;    // .
            case 76: return 0x38;    // /
            case 115: return 0x39;   // CapsLock
            case 120: return 0x46;   // SysRq（PrintScreen）
            case 116: return 0x47;   // ScrollLock
            case 121: return 0x48;   // Break（Pause）
            case 124: return 0x49;   // Insert
            case 122: return 0x4A;   // Home
            case 92: return 0x4B;    // PageUp
            case 112: return 0x4C;   // ForwardDel（Delete）
            case 123: return 0x4D;   // End
            case 93: return 0x4E;    // PageDown
            case 22: return 0x4F;    // Right
            case 21: return 0x50;    // Left
            case 20: return 0x51;    // Down
            case 19: return 0x52;    // Up
            case 143: return 0x53;   // NumLock
            case 82: return 0x65;    // Menu（Application）
            case 113: return 0xE0;   // CtrlLeft
            case 59: return 0xE1;    // ShiftLeft
            case 57: return 0xE2;    // AltLeft
            case 117: return 0xE3;   // MetaLeft
            case 114: return 0xE4;   // CtrlRight
            case 60: return 0xE5;    // ShiftRight
            case 58: return 0xE6;    // AltRight
            case 118: return 0xE7;   // MetaRight
            default: return 0;
        }
    }
}