package com.macwin.app;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;

/**
 * 全屏沉浸式宿主 Activity。
 * 只有一个自绘 View（DesktopView），所有"窗口"都由它自己画、自己管。
 */
public class MainActivity extends Activity {

    /** 给 Privilege / VirtualAppDisplay 用的 application context */
    static android.content.Context appContext;

    private DesktopView desktop;
    private ScreenshotTool snip;
    /** 自绘虚拟键盘（合成真实 KeyEvent 注入 guest/宿主；不用系统软键盘）。 */
    private VirtualKeyboard vk;
    /** 打印按键到达层与当前焦点（排查"键盘进不了 App"）。`--ez key_debug true` 打开。 */
    private boolean keyDebug;


    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        appContext = getApplicationContext();
        // 桌面宿主别在后台被内存杀手干掉（见 DesktopService 类注释）
        DesktopService.ensure(this);
        Window w = getWindow();
        w.setBackgroundDrawableResource(android.R.color.black);
        w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            w.setAttributes(lp);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            w.setDecorFitsSystemWindows(false);
        }
        // 强制 sRGB 色彩模式：部分 ROM（如 HyperOS）在广色域模式下会把 shader 渐变颜色二次做 sRGB->linear 转换导致画面变暗
        try {
            w.setColorMode(android.content.pm.ActivityInfo.COLOR_MODE_DEFAULT);
        } catch (Throwable ignored) {
        }
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);

        // ★ 2026-11-22 延迟优化：真机默认 60Hz（支持 120）。实测 dumpsys display 的
        // DisplayModeDirector 里 PRIORITY_APP_REQUEST_RENDER_FRAME_RATE_RANGE 的
        // mMaxRefreshRate=60 —— 是 App 自己把上限压到 60，导致每次上屏多等 16.7ms。
        // 本机 android-37 stub 缺 LayoutParams.preferredDisplayRefreshRate / Window.setFrameRate，
        // 所以用反射调用（运行时 API 30+ 都有）。
        requestHighRefreshRate(w);

        // 根容器：DesktopRootLayout = 分层桌面（child 顺序 = z-order）；
        // 它把 DesktopView（控制器）、背景层、窗口层、SurfaceView（视频图层）、顶层按顺序摆好
        desktop = new DesktopView(this);
        DesktopRootLayout root = new DesktopRootLayout(this, desktop);
        // 截图工具（Ctrl+Alt+Q）：需要 Activity 的 Window 做 PixelCopy，所以挂在宿主层而不是 DesktopView 里
        snip = new ScreenshotTool(this, root);
        // 全局热键：shell 侧直接旁听物理键盘的 evdev（与窗口焦点无关）。
        // 为什么不能只靠 dispatchKeyEvent：guest 屏持有键盘焦点时按键在 InputDispatcher
        // 就被派给 guest 屏了，宿主这里一次都收不到（见 s1-diagnosis.md）。
        GuestServiceClient.get(this).setHotkeySink(new Runnable() {
            @Override
            public void run() {
                onGlobalHotkey();
            }
        });
        // 虚拟键盘：同样挂根容器的最顶层临时层（关闭时从视图树摘掉，零开销）
        vk = new VirtualKeyboard(this, root, desktop, snip);
        // 宿主侧截图入口：开始菜单/桌面上的「截图」内置项、以及托盘菜单都走这一条
        // （键盘焦点被系统收走时 Ctrl+Alt+Q 到不了宿主，所以要有非快捷键的入口）
        desktop.setScreenshotCallback(new Runnable() {
            @Override
            public void run() {
                if (snip != null) snip.start("builtin");
            }
        });
        // 虚拟键盘入口：开始菜单/桌面上的「键盘」内置项 → 开关同一张面板
        // （以前只能 adb 广播 --ez vk 打开，手指点不到；vk 建在 Activity 层，所以由这里注入）
        desktop.setVkToggleCallback(new Runnable() {
            @Override
            public void run() {
                if (vk != null) vk.toggle(!vk.visible());
            }
        });
        desktop.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                int l = 0, t = 0, r = 0, b = 0;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Insets i = insets.getInsets(
                            WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    l = i.left;
                    t = i.top;
                    r = i.right;
                    b = i.bottom;
                    // ★ 全面屏手势区：任务栏必须避开，否则短触被系统手势拦截（表现为必须长按才生效）
                    Insets g = insets.getInsets(
                            WindowInsets.Type.mandatorySystemGestures()
                                    | WindowInsets.Type.systemGestures());
                    b = Math.max(b, g.bottom);
                } else {
                    l = insets.getSystemWindowInsetLeft();
                    t = insets.getSystemWindowInsetTop();
                    r = insets.getSystemWindowInsetRight();
                    b = insets.getSystemWindowInsetBottom();
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && insets.getDisplayCutout() != null) {
                        android.view.DisplayCutout dc = insets.getDisplayCutout();
                        l = Math.max(l, dc.getSafeInsetLeft());
                        t = Math.max(t, dc.getSafeInsetTop());
                        r = Math.max(r, dc.getSafeInsetRight());
                        b = Math.max(b, dc.getSafeInsetBottom());
                    }
                }
                if (Build.VERSION.SDK_INT >= 30) {
                    android.util.Log.i("MacDesk", "INS sys=" + insets.getInsets(WindowInsets.Type.systemBars())
                            + " mandGest=" + insets.getInsets(WindowInsets.Type.mandatorySystemGestures())
                            + " sysGest=" + insets.getInsets(WindowInsets.Type.systemGestures())
                            + " tappable=" + insets.getInsets(WindowInsets.Type.tappableElement()));
                }
                // 挖孔的真实矩形（只让桌面图标避开它，不整体让位）
                if (Build.VERSION.SDK_INT >= 30) {
                    Insets c = insets.getInsets(WindowInsets.Type.displayCutout());
                    desktop.setCutoutRect(c.left, c.top, c.right, c.bottom);
                }
                desktop.setSafeInsets(l, t, r, b);
                // 搜索时会弹软键盘：把高度告诉桌面，让开始菜单/任务栏抬到键盘上方
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Insets ime = insets.getInsets(WindowInsets.Type.ime());
                    desktop.setImeBottom(ime.bottom);
                }
                return insets;
            }
        });
        setContentView(root);
        desktop.attachSurfaceHost(root);
        setupTextInput(root);
        desktop.setHostTask(getTaskId());   // 搜索抢焦点时用 `am task focus <id>`

        // 调试入口：adb shell am broadcast -a com.macwin.app.SELFTEST
        registerReceiver(new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(android.content.Context c, android.content.Intent intent) {
                if (desktop == null) return;
                String pkg = intent.getStringExtra("open_pkg");
                String act = intent.getStringExtra("open_act");
                if (pkg != null && act != null) {
                    desktop.openGuestComponent(pkg, act,
                            intent.getStringExtra("label") == null ? act : intent.getStringExtra("label"));
                }
                if (intent.getBooleanExtra("selftest", false)) desktop.runInputSelfTest();
                if (intent.getBooleanExtra("snip", false)) {
                    // 调试入口（不开物理键盘也能验截图链路）：--ez snip true
                    if (snip != null) snip.start("broadcast");
                }
                String text = intent.getStringExtra("send_text");
                if (text != null) desktop.sendTextToFocused(text);
                if (intent.hasExtra("dead_band")) {
                    desktop.setDeadBandDp(intent.getFloatExtra("dead_band", 10f));
                }
                if (intent.hasExtra("touch_async")) {
                    boolean v = intent.getBooleanExtra("touch_async", true);
                    com.macwin.app.GuestServerProcess.touchAsync = v;
                    desktop.refreshGuestsAsync();
                }
                if (intent.hasExtra("forget_session")) {
                    desktop.forgetSession();
                }
                if (intent.hasExtra("session_restore")) {
                    desktop.setSessionRestore(
                            intent.getBooleanExtra("session_restore", true));
                }
                if (intent.hasExtra("input_diag")) {
                    desktop.setInputDiag(intent.getBooleanExtra("input_diag", true));
                }
                if (intent.hasExtra("zoom")) {
                    desktop.setZoomFocused(intent.getIntExtra("zoom", 100));
                }
                if (intent.hasExtra("video_bitrate_kbps")) {
                    desktop.setRemoteVideoBitrateFocused(intent.getIntExtra("video_bitrate_kbps", 4000));
                }
                if (intent.hasExtra("video_buffer_frames")) {
                    desktop.setRemoteVideoBufferFocused(intent.getIntExtra("video_buffer_frames", 2));
                }
                if (intent.getBooleanExtra("dump_state", false)) desktop.dumpInputState();
                if (intent.getBooleanExtra("resize_probe", false)) desktop.resizeProbe();
                if (intent.hasExtra("launch_user_pkg")) {
                    // 调试：启动指定「包名 + 用户」的应用（应用分身）
                    desktop.launchPackage(intent.getStringExtra("launch_user_pkg"),
                            intent.getIntExtra("user", 0));
                }
                if (intent.hasExtra("mouse_mode")) {
                    // 调试：焦点窗口的「输入方式」（per-app，会写进 app_cfg）。
                    // 旧版本这里是 boolean extra（false=触摸 / true=注入鼠标）：保留兼容。
                    desktop.setMouseModeFocused(intent.getBooleanExtra("mouse_mode", true) ? 1 : 0);
                }
                if (intent.hasExtra("mouse_mode_val")) {
                    // 调试：三档鼠标（0=触摸 1=注入鼠标 2=真鼠标 uhid）
                    desktop.setMouseModeFocused(intent.getIntExtra("mouse_mode_val", 0));
                }
                if (intent.hasExtra("right_click_selftest")) {
                    // 右键自检：--ez right_click_selftest true [--ez press_first true] [--ei right_click_mode 0|1]
                    desktop.runSideButtonSelfTest(
                            intent.getBooleanExtra("press_first", false),
                            intent.getIntExtra("right_click_mode", 0));
                }
                if (intent.hasExtra("right_click")) {
                    // 调试：右键行为（0=返回 1=穿透给 App）
                    desktop.setRightClickFocused(intent.getIntExtra("right_click", 0));
                }
                if (intent.hasExtra("key_mode")) {
                    // 调试：键盘通道（0=注入 1=uhid 真键盘）
                    desktop.setKeyModeFocused(intent.getIntExtra("key_mode", 0));
                }
                if (intent.hasExtra("bar_pinned")) {
                    // 调试：任务栏常显（验证"全屏 + 常显 → 不隐藏"这条规则）
                    desktop.setBarPinned(intent.getBooleanExtra("bar_pinned", false));
                }
                if (intent.hasExtra("vd_budget_mp")) {
                    // 调试：像素预算 A/B（>0 = 手动指定百万像素，0 = 回到主屏实际像素）
                    desktop.setVdBudgetMp(intent.getFloatExtra("vd_budget_mp", 0f));
                }
                if (intent.hasExtra("maximize")) {
                    // 调试：直接设置焦点窗口是否全屏（adb 驱动测试用，避免去猜面板坐标）
                    desktop.setMaximizedFocused(intent.getBooleanExtra("maximize", true));
                }
                if (intent.hasExtra("dump_windows")) {
                    desktop.dumpWindows();
                }
                // ---- 远端设备（R6）：设备 tab / 添加 / 连接 / 断开 / 导出状态
                String addDevice = intent.getStringExtra("add_device");
                if (addDevice != null) desktop.debugAddDevice(addDevice);
                String connectDevice = intent.getStringExtra("connect_device");
                if (connectDevice != null) desktop.debugConnectDevice(connectDevice);
                String disconnectDevice = intent.getStringExtra("disconnect_device");
                if (disconnectDevice != null) desktop.debugDisconnectDevice(disconnectDevice);
                String removeDevice = intent.getStringExtra("remove_device");
                if (removeDevice != null) desktop.debugRemoveDevice(removeDevice);
                // 远端像素通路档（codec|imagereader|gl）：--es remote_sink gl
                String sink = intent.getStringExtra("remote_sink");
                if (sink != null) {
                    com.macwin.app.adb.RemoteDeployer.sinkMode = sink.trim();
                    android.util.Log.i("MacDesk", "remote sink 设为 " + com.macwin.app.adb.RemoteDeployer.sinkMode);
                }
                if (intent.getBooleanExtra("devices_tab", false)) desktop.openDevicesTab();
                if (intent.getBooleanExtra("add_device_prompt", false)) desktop.requestAddDevice();
                if (intent.getBooleanExtra("dump_devices", false)) desktop.dumpDevices();
                // R11：直接展开某台设备的 App 网格（--es device_apps 127.0.0.1:5557）
                String deviceApps = intent.getStringExtra("device_apps");
                if (deviceApps != null) desktop.debugOpenDeviceApps(deviceApps);
                // ---- USB-OTG（R9）：全量快照 / 共享连接清单 / 真连一遍
                String usbFixture = intent.getStringExtra("usb_fixture");
                if (usbFixture != null) desktop.debugUsbFixture(usbFixture);
                String addUsb = intent.getStringExtra("add_usb");
                if (addUsb != null) desktop.debugAddUsb(addUsb);
                if (intent.getBooleanExtra("dump_usb", false)) desktop.dumpUsb();
                if (intent.getBooleanExtra("dump_adb", false)) desktop.dumpAdb();
                // 读对端 server 日志尾部（真机上排查"首帧之后不再有包"只能靠它）
                // 读远端屏的设备侧诊断行（0 帧排查）
                if (intent.getBooleanExtra("remote_diag", false)) {
                    desktop.dumpRemoteDiag(intent.getStringExtra("target"),
                            intent.getIntExtra("win", 1));
                }
                // 在对端跑一条 shell（真机排查编码器/GL 侧问题只能这样）
                if (intent.hasExtra("remote_cmd")) {
                    desktop.runRemoteShell(intent.getStringExtra("target"),
                            intent.getStringExtra("remote_cmd"));
                }
                // 给远端推文件（装探针 APK 用）：--es push_local <本机路径> --es push_dest <远端路径>
                if (intent.hasExtra("push_local")) {
                    desktop.debugPushRemote(intent.getStringExtra("target"),
                            intent.getStringExtra("push_local"),
                            intent.getStringExtra("push_dest"));
                }
                // 按包名给远端开窗（跳过开始菜单设备页）：--es remote_pkg com.macwin.fpsprobe
                if (intent.hasExtra("remote_pkg")) {
                    desktop.debugOpenRemoteApp(intent.getStringExtra("target"),
                            intent.getStringExtra("remote_pkg"));
                }
                if (intent.getBooleanExtra("dump_remote_log", false)) {
                    desktop.dumpRemoteLog(intent.getStringExtra("target"));
                }
                // 回归入口：把 USB 共享连接登记项单独注销（不动设备状态），复现「0:不合法」
                if (intent.getBooleanExtra("drop_share", false)) desktop.debugDropUsbShare();
                if (intent.getBooleanExtra("adb_share_selfcheck", false)) {
                    desktop.debugAdbShareCheck(intent.getStringExtra("share_host"));
                }
                if (intent.getBooleanExtra("usb_selfcheck", false)) desktop.debugUsbSelfCheck();
                // 连接动作拆段探针（定位“哪一步让手机重枚举”）：--ei usb_probe 0|1|2|3
                if (intent.hasExtra("usb_probe")) {
                    desktop.debugUsbProbe(intent.getIntExtra("usb_probe", 0));
                }
                if (intent.getBooleanExtra("usb_connect", false)) {
                    desktop.debugUsbConnect(intent.getStringExtra("usb_target"));
                }
                if (intent.getBooleanExtra("dump_winmenu", false)) desktop.dumpWindowMenu();
                // 全局音频调试：--es audio on|off [--es target host:port]
                // （也接受 --ez audio true|false：boolean extra 取不到字符串，这里两种写法都认）
                String audioMode = intent.getStringExtra("audio");
                if (audioMode == null && intent.hasExtra("audio")) {
                    audioMode = intent.getBooleanExtra("audio", false) ? "on" : "off";
                }
                if (audioMode != null) {
                    desktop.debugRemoteAudio(audioMode, intent.getStringExtra("target"));
                }
                if (intent.hasExtra("remote_flip")) {
                    // 远端画面整体颠倒时的开关（详见 RemoteWindow.flip180 注释）
                    com.macwin.app.device.RemoteWindow.flip180 = intent.getBooleanExtra("remote_flip", true);
                    android.util.Log.i("MacDesk", "remote flip180=" + com.macwin.app.device.RemoteWindow.flip180);
                }
                if (intent.hasExtra("remote_fit")) {
                    // 调试：远端窗口的视口填充（fit/crop）——只改宿主侧几何，不动对端 VD
                    desktop.setRemoteFillDebug(intent.getStringExtra("remote_fit"));
                }
                if (intent.getBooleanExtra("remote_reopen", false)) {
                    // 调试：按窗口比例受控重建远端屏（**会重启该 App**，显式动作）
                    desktop.reopenFocusedRemote("debug");
                }
                if (intent.hasExtra("profile")) {
                    // 三指标档案："1080x1920@320"（也可只给 "1920x1080"，缺的 dpi 沿用当前值）
                    desktop.setProfileFocused(intent.getStringExtra("profile"));
                }
                if (intent.getStringExtra("wgeom") != null) {
                    // 调试：按标题摆窗口几何（"Via:0,0,1640,1007"），验证退出全屏还原用
                    desktop.setWindowGeometryDebug(intent.getStringExtra("wgeom"));
                }
                if (intent.hasExtra("strict")) {
                    // 锁定分辨率（0=跟随窗口 1=锁档案），与面板开关同路径
                    desktop.setStrictResFocused(intent.getBooleanExtra("strict", false));
                }
                if (intent.hasExtra("app_panel")) {
                    // 面板调试：直接打开设置面板到指定标签（1=分辨率），键盘输入链路靠它做自动化验证
                    desktop.openAppPanelDebug(intent.getIntExtra("app_panel", 1));
                }
                if (intent.hasExtra("force_vd")) {
                    // 实验用：直接改虚拟屏尺寸（验证 rotation 会不会被 resize 重置）
                    desktop.forceVd(intent.getStringExtra("force_vd"));
                }
                if (intent.hasExtra("dpi_step")) {
                    // 只循环密度（分辨率不动）
                    desktop.cycleDpiFocused();
                }
                if (intent.hasExtra("zoom")) {
                    // 旧入口：已废弃（现在改 dpi 用 dpi_step / profile）
                    android.util.Log.i("MacDesk", "zoom 广播已废弃：改用 dpi_step 或 profile");
                }
                if (intent.hasExtra("rot")) {
                    desktop.setRotationFocused(intent.getIntExtra("rot", -1));
                }
                if (intent.getBooleanExtra("pinch", false)) desktop.runPinchTest();
                if (intent.getBooleanExtra("icon_drag_test", false)) desktop.runIconDragTest();
                if (intent.getBooleanExtra("dump_desk_icons", false)) desktop.dumpDeskIcons();
                if (intent.getBooleanExtra("reset_desk_dpi", false)) desktop.resetDeskDpi();
                if (intent.getBooleanExtra("restore_icons", false)) desktop.restoreDeskIconsFromBackup();
                if (intent.getStringExtra("set_icons") != null) {
                    desktop.restoreDeskIconsBySpec(intent.getStringExtra("set_icons"));
                }
                if (intent.getBooleanExtra("dump_apps", false)) desktop.dumpApps();
                if (intent.getStringExtra("menu_drag_drop") != null) {
                    // 调试：模拟把开始菜单磁贴拖到桌面（走真实落位代码）
                    desktop.debugMenuDragDrop(intent.getStringExtra("menu_drag_drop"),
                            intent.getIntExtra("drop_x", 800),
                            intent.getIntExtra("drop_y", 600));
                }
                if (intent.getBooleanExtra("dump_config", false)) desktop.dumpConfig();
                if (intent.getBooleanExtra("pin_focused", false)) desktop.togglePinFocused();
                if (intent.hasExtra("burst")) {
                    // 随机输入突发：--ei burst 20 [--ez burst_mouse true]
                    desktop.runInputBurst(intent.getIntExtra("burst", 10),
                            intent.getBooleanExtra("burst_mouse", false),
                            intent.getBooleanExtra("burst_edge", false));
                }
                if (intent.hasExtra("dump_profiles")) {
                    desktop.dumpProfiles();
                }
                if (intent.hasExtra("fit")) {
                    desktop.setFitFocused(intent.getBooleanExtra("fit", false));
                }
                if (intent.hasExtra("close_all")) {
                    desktop.closeAllWindows();
                }
                if (intent.hasExtra("reset_icons")) {
                    desktop.resetDeskIcons();
                }
                if (intent.getBooleanExtra("uhid_selftest", false)) desktop.runUhidSelfTest();
                if (intent.getBooleanExtra("wheel_selftest", false)) desktop.runWheelSelfTest();
                if (intent.getBooleanExtra("chrome_selftest", false)) desktop.runChromeSelfTest();
                // 恢复某个被关掉（挂起）的窗口：--es resume_pkg com.android.calendar
                // （会话/挂起模型自检用；和点开始菜单走同一条 resumeSuspended 路径）
                String resumePkg = intent.getStringExtra("resume_pkg");
                if (resumePkg != null) desktop.resumePackageDebug(resumePkg);
                if (intent.hasExtra("start_menu")) {
                    desktop.toggleStartMenuDebug(intent.getBooleanExtra("start_menu", true));
                }
                // 滚轮方向（验收用）：--ez wheel_natural true|false
                if (intent.hasExtra("wheel_natural")) {
                    desktop.setWheelNatural(intent.getBooleanExtra("wheel_natural", false));
                }
                if (intent.getBooleanExtra("multitouch_selftest", false)) desktop.runMultiTouchSelfTest();
                if (intent.getBooleanExtra("mouse_drag_test", false)) desktop.runMouseDragTest();
                // 捏合手势（模拟器/无鼠标环境验证用）：
                //   --ei pinch_wheel 3     以焦点窗口中心为点，滚 3 格（放大）
                //   --ei pinch_wheel -3    滚 3 格（捏合）
                //   --ez pinch_enabled false|true  系统级开关
                // 鼠标语义（等价面板「鼠标语义」）：--es mouse_scheme scrcpy|mouse|touch
                if (intent.getBooleanExtra("hover_test", false)) desktop.runHoverTest();
                if (intent.getBooleanExtra("mouse_lostup_test", false)) desktop.runLostUpTest();
                if (intent.hasExtra("mouse_scheme")) {
                    desktop.setMouseScheme(intent.getStringExtra("mouse_scheme"));
                }
                if (intent.hasExtra("pinch_enabled")) {
                    desktop.setPinchEnabled(intent.getBooleanExtra("pinch_enabled", true));
                }
                if (intent.getBooleanExtra("dump_tray", false)) desktop.dumpTrayRows();
                // 捏合手势自检（合成 Ctrl / 滚轮 / 鼠标拖动，走真实分发链）：
                //   --ez pinch_selftest true
                if (intent.getBooleanExtra("pinch_selftest", false)) desktop.runPinchSelfTest();
                if (intent.hasExtra("pinch_wheel")) {
                    desktop.pinchDebugWheel(intent.getIntExtra("pinch_wheel", 0));
                }
                if (intent.hasExtra("raw_mouse")) {
                    desktop.setRawMouse(intent.getBooleanExtra("raw_mouse", false));
                }
                // 独占鼠标：--ez exclusive_mouse true|false  --ei exclusive_exit_key <keycode>
                // （默认 111 = Esc；也可 --ez exclusive_enabled false 关掉自动锁定）
                if (intent.hasExtra("exclusive_enabled")) {
                    desktop.setExclusiveEnabled(intent.getBooleanExtra("exclusive_enabled", true));
                }
                if (intent.hasExtra("exclusive_exit_key")) {
                    desktop.setExclusiveExitKey(intent.getIntExtra("exclusive_exit_key", 111));
                }
                if (intent.hasExtra("exclusive_mouse")) {
                    desktop.setExclusiveMouse(intent.getBooleanExtra("exclusive_mouse", false));
                }
                if (intent.hasExtra("desktop_renderer")) {
                    desktop.setRendererMode(intent.getStringExtra("desktop_renderer"));
                }
                if (intent.hasExtra("frame_transport")) {
                    desktop.setFrameTransport(intent.getStringExtra("frame_transport"));
                }
                if (intent.hasExtra("probe")) {
                    desktop.inputProbe(intent.getBooleanExtra("probe", false));
                }
                // 帧率探针（诊断）：--ez fps_probe true|false
                //   强制每帧自触发重绘，量宿主桌面真实帧率（空闲时 onDraw 根本不跑）
                if (intent.hasExtra("fps_probe")) {
                    desktop.setFpsProbe(intent.getBooleanExtra("fps_probe", false));
                }
                if (intent.hasExtra("bar_hot_dp")) {
                    // 调底边任务栏热区高度（全屏呼出用）：--ef bar_hot_dp 4
                    desktop.setBarHotDp(intent.getFloatExtra("bar_hot_dp", 3f));
                }
                if (intent.hasExtra("key_debug")) keyDebug = intent.getBooleanExtra("key_debug", false);
                if (intent.getBooleanExtra("textinput", false)) showTextInput();
                // 不需要键盘的截图入口（验收/兜底用）：键盘焦点被系统抢走时
                // Ctrl+Alt+Q 根本到不了 dispatchKeyEvent（VRI 直接 drop），广播不受影响。
                if (intent.getBooleanExtra("screenshot", false) && snip != null) {
                    snip.start("debug");
                }
                // 虚拟键盘（自绘面板，按键走真实注入通道；**不是**系统软键盘）
                //   --ez vk true|false        开关面板
                //   --es vk_target guest|host 注入目标
                //   --ez vk_selftest true     自动跑「Ctrl→Alt→Q→全抬」（target 强制 host）
                if (vk != null) {
                    if (intent.hasExtra("vk")) vk.toggle(intent.getBooleanExtra("vk", true));
                    String vkTarget = intent.getStringExtra("vk_target");
                    if (vkTarget != null) vk.setTarget(vkTarget);
                    if (intent.getBooleanExtra("vk_selftest", false)) vk.selfTest();
                }
            }
        }, new android.content.IntentFilter("com.macwin.app.DEBUG"),
                android.content.Context.RECEIVER_EXPORTED);

        // 调试入口：am start ... --es launch_pkg com.android.browser
        //           --es desktop_renderer view_hierarchy|legacy_canvas
        String pkg = getIntent() == null ? null : getIntent().getStringExtra("launch_pkg");
        if (pkg != null) desktop.launchPackage(pkg);
        String renderer = getIntent() == null ? null
                : getIntent().getStringExtra("desktop_renderer");
        if (renderer != null) desktop.setRendererMode(renderer);
        if (getIntent() != null && getIntent().getBooleanExtra("inputtest", false)) {
            desktop.runInputSelfTest();
        }
        applyImmersive();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyImmersive();
    }

    /**
     * shell 侧全局热键命中（Ctrl+Alt+Q，与窗口焦点无关）。
     *
     * <p>去重：宿主有焦点时 {@link #dispatchKeyEvent} 那条快路径也会触发一次，这里以
     * "选区是否已在"为闸门吞掉重复的第二次（连按/双通道不会开两个选区）。
     */
    private void onGlobalHotkey() {
        if (snip == null) {
            android.util.Log.w("MacDesk", "hotkey: 忽略 name=global-hotkey reason=snip=null");
            return;
        }
        if (snip.active()) {
            android.util.Log.i("MacDesk", "hotkey: 忽略 name=global-hotkey reason=选区进行中");
            return;
        }
        android.util.Log.i("MacDesk", "hotkey: 触发 name=global-hotkey 选区未开");
        snip.start("global-hotkey");
    }

    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        // 截图（Ctrl+Alt+Q）：必须在把按键转发进 guest 之前吃掉。
        // 选区进行中还要吞掉所有按键（Esc/返回 = 取消），否则半截选区时按键会漏进 App。
        if (snip != null) {
            if (snip.active()) {
                snip.handleKey(event);
                return true;
            }
            if (ScreenshotTool.isHotkey(event)) {
                snip.start("hotkey");
                return true;
            }
        }
        // 搜索态直接在这里吃掉实体键盘：Activity 永远在前台，不会因为子 View 被
        // detach/attach（桌面分层重构）而丢焦点导致"只进第一个字符"。
        if (desktop != null && desktop.handleSearchKey(event)) return true;
        // App 面板开着时同样在这里吃键（面板一重排子 View 会丢焦点 → 只进第一个字符）。
        // 内部先分派：分辨率标签 → 宽高输入；其它标签 → 渲染缩放。
        // ★ 必须带 appPanel.open 守卫：这里是无条件调用点，不加守卫会把**所有**数字键吞掉，
        //   guest 永远收不到数字（用户报的"按数字弹出渲染缩放、没输入到 App"）。
        if (desktop != null && desktop.isAppPanelOpen() && desktop.handlePanelKey(event)) return true;
        // ★ 桌面快捷键 + 转发给 guest 也必须在这里做：分层渲染下 DesktopView 会丢焦点，
        //   按键到不了它的 dispatchKeyEvent（实测"字母/数字敲进 App 没反应"）。
        if (desktop != null) {
            if (keyDebug) {
                android.view.View f = getCurrentFocus();
                android.util.Log.i("MacDesk", "KEY(Activity) code=" + event.getKeyCode()
                        + " focus=" + (f == null ? "null" : f.getClass().getSimpleName())
                        + " handled?");
            }
            if (desktop.handleDesktopKey(event)) return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean onKeyDown(int keyCode, android.view.KeyEvent event) {
        if (keyCode == android.view.KeyEvent.KEYCODE_BACK && desktop != null && desktop.closeFocused()) {
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    // ------------------------------------------------------- 文本输入（中文）

    private android.widget.EditText inputBox;

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void setupTextInput(FrameLayout root) {
        // 用系统对话框承载输入：不改视图树层级，软键盘/中文输入法行为都是标准的
        desktop.setTextInputCallback(new Runnable() {
            @Override
            public void run() {
                showTextInput();
            }
        });
        // 设置面板里的「键盘输入」（分辨率等）：同一套系统输入框，支持软键盘 + 输入法 + 实体键盘
        desktop.setPrompt(new DesktopView.Prompt() {
            @Override
            public void show(final String title, String hint, String initial,
                             final java.util.function.Consumer<String> onOk) {
                showPrompt(title, hint, initial, onOk);
            }
        });
    }

    /**
     * 通用单行文本输入框（面板里打字代替一格一格点）。
     *
     * <p>inputType 故意用 TEXT 而不是 NUMBER：分辨率要允许输入 {@code 1920x1080@320} 里的
     * {@code x} 和 {@code @}，纯数字键盘根本打不出来。
     */
    private void showPrompt(String title, String hint, String initial,
                            final java.util.function.Consumer<String> onOk) {
        final android.widget.EditText et = new android.widget.EditText(this);
        et.setSingleLine(true);
        et.setTextSize(16f);
        et.setHint(hint);
        et.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
        if (initial != null && !initial.isEmpty()) {
            et.setText(initial);
            // 全选：预填的是旧档案，用户打开就是要改它，直接打就把旧的换掉。
            // （不全选实测：光标落在中间，输入变成 2560x1440720x1280@320 这种拼串）
            et.selectAll();
            et.setSelectAllOnFocus(true);
        }
        android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(this,
                android.R.style.Theme_DeviceDefault_Dialog_NoActionBar);
        b.setTitle(title);
        b.setView(et);
        b.setPositiveButton("确定", new android.content.DialogInterface.OnClickListener() {
            @Override
            public void onClick(android.content.DialogInterface d, int w) {
                String t = et.getText().toString().trim();
                if (!t.isEmpty() && onOk != null) onOk.accept(t);
            }
        });
        b.setNegativeButton("取消", null);
        android.app.AlertDialog d = b.create();
        d.getWindow().setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        d.setOnShowListener(new android.content.DialogInterface.OnShowListener() {
            @Override
            public void onShow(android.content.DialogInterface di) {
                et.requestFocus();
                android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod.InputMethodManager)
                                getSystemService(INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(et,
                        android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
            }
        });
        d.show();
    }

    private void showTextInput() {
        final android.widget.EditText et = new android.widget.EditText(this);
        et.setHint("输入文字，点「发送」送进当前窗口");
        et.setTextSize(15f);
        et.setSingleLine(false);
        et.setMinLines(2);
        android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(this,
                android.R.style.Theme_DeviceDefault_Dialog_NoActionBar);
        b.setTitle("发送文本到窗口");
        b.setView(et);
        b.setPositiveButton("发送", new android.content.DialogInterface.OnClickListener() {
            @Override
            public void onClick(android.content.DialogInterface d, int w) {
                String t = et.getText().toString().trim();
                if (!t.isEmpty() && desktop != null) desktop.sendTextToFocused(t);
            }
        });
        b.setNegativeButton("取消", null);
        android.app.AlertDialog d = b.create();
        d.getWindow().setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        d.setOnShowListener(new android.content.DialogInterface.OnShowListener() {
            @Override
            public void onShow(android.content.DialogInterface di) {
                et.requestFocus();
                android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod.InputMethodManager)
                                getSystemService(INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(et,
                        android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
            }
        });
        d.show();
    }

    @SuppressWarnings("deprecation")

    /** 用反射请求 120Hz：本机 android-37 stub 缺 preferredDisplayRefreshRate / setFrameRate。 */
    private void requestHighRefreshRate(Window w) {
        float target = 120f;
        boolean ok = false;
        try {
            WindowManager.LayoutParams lp = w.getAttributes();
            java.lang.reflect.Field f =
                    WindowManager.LayoutParams.class.getField("preferredDisplayRefreshRate");
            f.setFloat(lp, target);
            w.setAttributes(lp);
            ok = true;
        } catch (Throwable ignored) {
        }
        try {
            java.lang.reflect.Method m = Window.class.getMethod(
                    "setFrameRate", float.class, int.class);
            // FRAME_RATE_COMPATIBILITY_FIXED_SOURCE = 1
            m.invoke(w, target, 1);
            ok = true;
        } catch (Throwable ignored) {
        }
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                WindowManager.LayoutParams lp = w.getAttributes();
                android.view.Display d = w.getWindowManager().getDefaultDisplay();
                android.view.Display.Mode best = null;
                if (d != null) {
                    for (android.view.Display.Mode m : d.getSupportedModes()) {
                        if (best == null || m.getRefreshRate() > best.getRefreshRate()) best = m;
                    }
                }
                if (best != null && best.getRefreshRate() > 61f) {
                    lp.preferredDisplayModeId = best.getModeId();
                    w.setAttributes(lp);
                    ok = true;
                }
            }
        } catch (Throwable ignored) {
        }
        android.util.Log.i("MacDesk", "请求高刷新率 target=" + target + " ok=" + ok);
    }

    private void applyImmersive() {
        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController c = w.getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            w.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }
}
