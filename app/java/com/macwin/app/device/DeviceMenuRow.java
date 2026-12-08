package com.macwin.app.device;

/**
 * 开始菜单「设备」tab 里的一行（由 {@code DesktopView} 每帧构建，交给 {@code Taskbar} 绘制/命中）。
 *
 * <p>为什么用"数据行"而不是让 Taskbar 直接读注册表：Taskbar 只负责几何与像素，
 * 列表内容（本机 / USB 分区 / 远端目标 / 添加 / 「‹ 返回设备」）属于桌面控制器的状态；
 * 展开设备后的 App 是**网格**不是行（见 {@code Taskbar#deviceApps}）。
 * 让 Taskbar 反向依赖注册表会把"菜单长什么样"和"设备怎么连"搅在一起（本仓的老毛病）。
 */
public final class DeviceMenuRow {

    /** 本机（固定第一条，不可连接/断开）。 */
    public static final int KIND_LOCAL = 0;
    /** 已保存的远端目标。 */
    public static final int KIND_TARGET = 1;
    /** ＋ 添加设备（调宿主输入框）。 */
    public static final int KIND_ADD = 2;
    /** ‹ 返回设备列表（从某台设备的 App 列表里退回）。 */
    public static final int KIND_BACK = 4;
    /** 一个物理 USB 设备（含不是 adb 的，灰显 + 原因）。 */
    public static final int KIND_USB = 5;
    /** 纯说明行（USB 分区标题 / 空态诊断 / 无 adb 接口的汇总），没有动作。 */
    public static final int KIND_NOTE = 6;

    public final int kind;
    /** 主标题（label / App 名）。 */
    public final String title;
    /** 副标题（host:port / 包名 / 状态原因）。 */
    public final String sub;
    /** 仅 KIND_TARGET：{@link RemoteTarget} 的状态（决定状态 chip 的颜色）。 */
    public final int state;
    /** 仅 KIND_TARGET：右侧动作文案（"连接"/"断开"/"连接中…"）。 */
    public final String action;
    /** 仅 KIND_TARGET/KIND_USB：关联的数据对象（行被点中后由 DesktopView 取用）。 */
    public final Object payload;

    public DeviceMenuRow(int kind, String title, String sub, int state, String action, Object payload) {
        this.kind = kind;
        this.title = title == null ? "" : title;
        this.sub = sub == null ? "" : sub;
        this.state = state;
        this.action = action == null ? "" : action;
        this.payload = payload;
    }

    public static DeviceMenuRow local(String hostPort, String note) {
        return new DeviceMenuRow(KIND_LOCAL, "本机", hostPort + (note == null ? "" : " · " + note),
                RemoteTarget.CONNECTED, "", null);
    }

    public static DeviceMenuRow target(RemoteTarget t) {
        String action;
        switch (t.state) {
            case RemoteTarget.CONNECTING:
                action = "连接中…";
                break;
            case RemoteTarget.CONNECTED:
                action = "断开";
                break;
            default:
                action = "连接";
                break;
        }
        String sub = t.host + ":" + t.port;
        if (t.state == RemoteTarget.FAILED && t.lastError != null && !"-".equals(t.lastError)) {
            sub = sub + " · " + firstLine(t.lastError);
        }
        return new DeviceMenuRow(KIND_TARGET, t.label, sub, t.state, action, t);
    }

    public static DeviceMenuRow add() {
        return new DeviceMenuRow(KIND_ADD, "＋ 添加设备", "输入 ip:port（adb 端口）", RemoteTarget.IDLE, "", null);
    }

    public static DeviceMenuRow back(String deviceLabel) {
        return new DeviceMenuRow(KIND_BACK, "‹ 返回设备", deviceLabel, RemoteTarget.IDLE, "", null);
    }

    /** 说明行：「USB 设备」分区标题、空态诊断行、汇总行。 */
    public static DeviceMenuRow note(String title, String sub) {
        return new DeviceMenuRow(KIND_NOTE, title, sub, RemoteTarget.IDLE, "", null);
    }

    /**
     * 一个物理 USB 设备行。
     *
     * <p>四种形态各自要能回答一个问题：<br>
     * ① 不是 adb 设备 → “我插的到底是什么”（灰显 + 接口三元组）；<br>
     * ② adb 但未授权 → “为什么点不动 + 下一步点哪”（动作=授权）；<br>
     * ③ 等待授权中 → “点了有反应，不是卡死”（真机实测 request → granted 约 3.7s）；<br>
     * ④ 已授权且已有目标 → **与 Wi-Fi 行完全一致**：payload 就是这个 {@link RemoteTarget}，
     *       点击直接交给 {@code onTargetTap}（连接/断开/展开 App 列表）。
     */
    public static DeviceMenuRow usb(UsbDevices.Row r, RemoteTarget t, boolean pending) {
        String title = r.title();
        if (!r.adb) {
            return new DeviceMenuRow(KIND_USB, title, r.notAdbReason(), RemoteTarget.IDLE, "", null);
        }
        // 已授权且已有目标时，payload 就是那个 **RemoteTarget 对象本身**（与 KIND_TARGET 完全一样）：
        // 点击分派直接交给 onTargetTap，不需要在点击时再按 vid:pid 重新查一遍 —— 那一步曾把"
        // 已连接的那台"查成另一条目标（serial 可读/不可读时 key 不同），是 USB 行行为与 Wi-Fi 行
        // 分岔的根源。
        if (pending) {
            return new DeviceMenuRow(KIND_USB, title,
                    "等待授权…系统弹窗（真机实测约 4s，可带勾“默认打开”）",
                    RemoteTarget.CONNECTING, "等待授权…", r);
        }
        if (!r.granted) {
            // 重枚举之后旧实例的授权作废：这一行要能看出"不是设备坏了，是在等授权"。
            // 已登记的目标会把 lastError 写成同一句话（见 DeviceRegistry.usbApplyEnumeration）。
            String why = t != null && t.state == RemoteTarget.NEED_AUTH && t.lastError != null
                    && !"-".equals(t.lastError)
                    ? firstLine(t.lastError) : "未授权 · 点一下弹系统授权窗（授权后自动继续）";
            return new DeviceMenuRow(KIND_USB, title, why, RemoteTarget.NEED_AUTH, "授权", r);
        }
        if (t == null) {
            // 还没登记过目标（从未点过"连接"）：payload 只能是扫描行，点击时才需要建目标
            return new DeviceMenuRow(KIND_USB, title, "已授权 · 点一下连接（USB 直连 adbd bulk）",
                    RemoteTarget.IDLE, "连接", r);
        }
        String action;
        switch (t.state) {
            case RemoteTarget.CONNECTING:
                action = "连接中…";
                break;
            case RemoteTarget.CONNECTED:
                action = "断开";
                break;
            case RemoteTarget.NEED_AUTH:
                // 授权广播已到、重连正在排队：按钮仍是"授权"，但点它只会继续同一条流程
                action = "授权";
                break;
            default:
                action = "连接";
                break;
        }
        // 已连接：标题里已经有厂商/型号/VID:PID，这里补 bus-dev（同型号多台时唯一能区分的信息）
        String sub = "已授权 · USB 直连 adbd" + (r.busDev.isEmpty() ? "" : " · bus " + r.busDev);
        if (t.state == RemoteTarget.NEED_AUTH) {
            sub = "未授权（重枚举后旧授权作废）· 等系统授权后自动重连";
        } else if (t.state == RemoteTarget.FAILED && t.lastError != null && !"-".equals(t.lastError)) {
            sub = "已授权 · " + firstLine(t.lastError);
        }
        return new DeviceMenuRow(KIND_USB, title, sub, t.state, action, t);
    }

    /** 失败原因可能带整段远端 log：行里只显示第一行（详情看 logcat）。 */
    private static String firstLine(String s) {
        int i = s.indexOf('\n');
        String one = i < 0 ? s : s.substring(0, i);
        return one.length() > 46 ? one.substring(0, 46) + "…" : one;
    }
}
