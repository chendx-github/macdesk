# MacDesk

**把第三方 Android App 装进自绘窗口的桌面环境。**

一个全屏自绘桌面（Windows/macOS 手感），把**别的 App** 托管到「每窗口一块 TRUSTED 虚拟屏」里：
画面以 `Surface → 纹理` 直连回自己的 canvas，输入反向注入回那块屏。

- 纯 framework API，**零第三方依赖**，不需要 Gradle（`./build.sh` 一条命令出包）
- 需要**特权身份**（Shizuku 借 shell，或平台签名 priv-app）才能建可信虚拟屏
- 目标：Android 14+（真机实测 Android 15 / 16 / API 36）

---

## 1. 它长什么样

```
App 进程（宿主 / 控制器 / 合成）
  MainActivity            全屏、隐藏系统栏、按键与广播入口
   └ DesktopRootLayout     分层容器：背景层 / 窗口层 / 顶层（child 顺序 = z-order）
      ├ DesktopView        大脑：窗口栈、命中测试、手势状态机、面板、会话
      ├ WindowLayer        把每窗口的纹理按 texGeom 合成到 canvas（圆角 / 裁剪 / alpha）
      └ MacWindow          单窗口几何 + chrome（三颗键、下拉箭头、拖拽带、缩放手柄）
                 │
                 │ AIDL：Surface 跨进程直连 + 注入命令
                 ▼
shell 进程（uid 2000，由 Shizuku 拉起）
  GuestUserService        createVirtualDisplay(TRUSTED…) / am start / 注入 / uhid / 逃逸救援
```

**为什么这么设计**：第三方 App 的窗口没法被"搬进"另一个 App 的 View 里，所以每个窗口
背后是一块独立的虚拟屏；屏幕画面是纹理，窗口只是这块屏的一个视口。

---

## 2. 30 秒跑起来

```bash
export ANDROID_SDK_ROOT=$HOME/android-sdk   # 需要 build-tools 37 + platform android-37
./build.sh install                          # 编译 + adb install -r
./build.sh run                              # 编译 + 安装 + 启动
./build.sh logcat                           # 看日志（tag: MacDesk / MacDeskSvc / MacDeskFrame）
```

**运行前提**（决定能力上限，见下表）：

| 条件 | 结果 |
|---|---|
| Shizuku 已授权（借 shell 身份） | ✅ 全功能：可信虚拟屏、托管任意 App、注入、uhid 真键鼠 |
| 平台签名 + priv-app 安装 | ✅ 同上（不依赖 Shizuku） |
| 都没有 | ⚠️ 退化成应用内非可信屏：**子页面会逃逸到手机主屏**，托管能力受限 |

**构建依赖说明**

- SDK 侧：`build-tools 37`（aapt2 / aidl / d8 / zipalign / apksigner）+ `platforms/android-37`。
- `libs/shizuku-*.jar`：来自 [Shizuku](https://github.com/RikkaApps/Shizuku)（仅用于编 AIDL/API，
  运行时不打包进 APK 依赖）。
- 可选 `tools/r8.jar`（[R8](https://r8.googlesource.com/r8)）：build-tools 自带的 `d8` 在 Shizuku 的
  AIDL jar 上会 `internal error`，`build.sh` 会优先用 `tools/r8.jar`；没有则退回 `d8`（可能失败）。
  放到 `tools/r8.jar` 即可（该目录不入库）。

`./build.sh install` 在部分 ROM 上会静默失败（小米/HyperOS 报 `INSTALL_FAILED_USER_RESTRICTED`），兜底：

```bash
adb push build/macdesk.apk /data/local/tmp/
adb shell pm install -r -d /data/local/tmp/macdesk.apk
# 注意：直接从 /sdcard 装会被 SELinux 挡（system_server 读不了 fuse），必须先搬到 /data/local/tmp
```

---

## 3. 架构与不变量

**两层进程**：宿主侧只做「画 + 算 + 转发」，一切需要特权的动作（建屏、启动、注入、uhid）
都在 shell 侧的 `GuestUserService` 里做。

**画面**：`VirtualDisplay → Surface →(AIDL 传 Surface)→ TextureView 纹理 → WindowLayer 合成`。
JPEG/ImageReader 抓帧链路保留为回滚档（`--es frame_transport image_reader`，重开窗口生效）。

**输入**：`DesktopView.onTouchEvent / dispatchKeyEvent` → 命中测试 → 坐标映射（`texGeom`）→
AIDL → `InputInjector`（`injectInputEvent` + `setDisplayId`）或 uhid 真设备 → 目标屏。

改代码前请先认这 5 条不变量（踩过的坑见 §7）：

1. **每窗口一块稳定的 VD，窗口只是视口**：拖窗口/改缩放**不重建屏、不 `release+create`**；
   要改逻辑分辨率只有一条路——改档案（`ScreenProfile`）。
2. **画与点同源**：几何只认 `MacWindow.texGeom()`（+`computeSlot/hitTest` 共用的一套矩形），
   否则「看到的位置 ≠ 点到的位置」。
3. **视图 == buffer == VD 输出**（三者同尺寸）；`slot` 允许不等，由 View 变换表达。
4. **关窗 = 释放**（不保留窗口/VD/进程），但**状态按 App 记住**：
   `app_prof`（分辨率档）· `app_cfg`（缩放/适配/输入/三颗键开关）· `app_geom`（窗口位置大小）。
5. **禁止**：`vd.release()` 后重建同用途屏、`setSurface(null)` 再绑、拆了重装 `TextureView`
   —— 三者分别会导致 task 迁主屏 / 永久黑窗 / 黑窗外加内存泄漏。

---

## 4. 目录地图（接手先看这张表）

| 路径 | 职责 |
|---|---|
| `app/java/com/macwin/app/MainActivity.java` | 宿主 Activity：全屏、按键/广播入口、截图工具接线 |
| `app/java/com/macwin/app/DesktopView.java` | **最大的那块**：窗口栈/命中/手势/面板/会话/任务栏联动（改它前先读 §3） |
| `app/java/com/macwin/app/DesktopRootLayout.java` | 分层容器，`applyStructure()` 决定层顺序（不重建 TextureView） |
| `app/java/com/macwin/app/WindowLayer.java` | 纹理合成、`texGeom` 落点、裁剪与 alpha |
| `app/java/com/macwin/app/MacWindow.java` | 单窗口几何 + chrome（三颗状态键 / 下拉箭头 / 拖拽带 / 缩放手柄） |
| `app/java/com/macwin/app/VirtualAppDisplay.java` | 一个窗口 ↔ 一块屏的门面（档案、缩放、旋转、挂起/释放、输入方式） |
| `app/java/com/macwin/app/SurfaceMirror.java` `GuestServiceClient.java` | 客户端：AIDL 建屏/传 Surface/注入 |
| `app/java/com/macwin/app/server/GuestUserService.java` | **shell 侧全部特权操作**：建屏 flags、am start、注入、uhid、逃逸救援 |
| `app/java/com/macwin/app/server/InputInjector.java` | 注入实现（触摸 / 鼠标 / 滚轮 / 鼠标语义 scrcpy·真鼠标·触摸） |
| `app/java/com/macwin/app/server/Uhid.java` | `/dev/uhid` 真键盘/真鼠标（对应 scrcpy 的 `--keyboard=uhid` / `--mouse=uhid`） |
| `app/java/com/macwin/app/ScreenProfile.java` | 设备档案（w×h×dpi）与预设/夹取规则 |
| `app/java/com/macwin/app/SettingsPanel.java` `Taskbar.java` | 自绘面板与任务栏（含开始菜单/拼音搜索） |
| `app/java/com/macwin/app/probe/` | 自带探针 Activity（输入手势判决），**不依赖第三方 App 做验证** |
| `app/server-remote/` | 远端那半边：打包成 dex 推到对端设备执行的注入器（`RemoteInject`） |
| `build.sh` | 免 Gradle 构建（aapt2 → aidl → javac → d8 → zipalign → apksigner） |

---

## 5. 现在能做什么

**窗口**：任意第三方 App 一窗一屏；拖动/缩放/三颗状态键（− □ ✕，可按 App 逐颗开关）/
双击顶部切换最大化（全屏时双击顶部退出）/最小化到任务栏/多窗口 z-order/
顶部下拉箭头开「App 设置」。

**每 App 的显示档案**：分辨率 × 密度 × 渲染缩放（25%–200%）、保持比例/铺满、
锁定分辨率、横竖屏（含 App 自身方向请求跟随）、像素封顶 = 主屏实际像素。

**输入**：
- 触摸映射（默认）/ 注入鼠标 / 真鼠标（uhid）三档，**per-App**；
- 鼠标语义 per-App 三档：`scrcpy`（左键按下拖动当一根手指）/ 真鼠标 / 触摸；
- uhid 真键盘可选；右键 返回/穿透 两档；滚轮方向两档；
- 多指手势（含双指捏合缩放：`Ctrl`+滚轮 / `Ctrl` 两点锚定 / 无锚点 `Ctrl` 拖动）；
- 实体键盘转发到焦点窗口。

**桌面**：任务栏（高度/常显/顺序与固定/长按菜单）、开始菜单（网格 + 拼音搜索 + 实体键盘输入）、
桌面图标（自由摆放 + 拖拽/对齐）、托盘（亮度 0–100%、媒体音量、静音）。

**系统**：截图（`Ctrl+Alt+Q`，或托盘，或广播）、会话恢复（关窗后按 App 记住几何/档案/缩放）、
应用分身（多用户同名包，`@uid` 区分）、App 逃逸救援（task 落到主屏就搬回来）。

---

## 6. 调试入口（全部走广播，不依赖 UI）

```bash
B="am broadcast -a com.macwin.app.DEBUG"
$B --ez dump_windows true        # 每窗口一行：几何/槽位/VD/zoom/chrome/挂起态
$B --ez dump_config true         # app_cfg / app_prof / app_geom / session / 写盘次数
$B --ez dump_state true          # 手势状态机当前模式
$B --ez chrome_selftest true     # 三颗状态键 + 下拉箭头/拖拽带 全链路自检（打 PASS/FAIL）
$B --ez screenshot true          # 走截图流程（键盘焦点不可用时的兜底）
$B --es launch_pkg <包名>        # 把某个 App 直接拉进窗口
$B --ei mouse_mode 0|1|2         # 该窗口输入方式：触摸 / 注入鼠标 / 真鼠标(uhid)
$B --es mouse_scheme scrcpy|mouse|touch   # 鼠标语义（per-App，落盘）
$B --ez mouse_drag_test true     # 合成 DOWN→MOVE×8→UP，验证注入链路
$B --ez hover_test true          # 悬停链路自检
$B --ez mouse_lostup_test true   # 模拟"丢了 UP"，验证状态自愈
```

常用日志：

```bash
adb logcat -s MacDesk MacDeskSvc MacDeskFrame
adb logcat | grep -E "svc: 建屏|svc: 救援|mouse MOVE|鼠标自愈|uhid"
```

判断标准：**先看 log 的下断言，再看截图**。视觉容易被「看着像」骗过，
日志里的 `key=value` 才是判据。

---

## 7. 平台坑（Android 侧的硬约束，换项目也适用）

| 现象 | 真因 / 判据 | 结论 |
|---|---|---|
| 子页面一跳转就跑到手机主屏 | 非 TRUSTED 虚拟屏承载不了别的 App 的 Activity；TRUSTED 屏只允许 display owner / `INTERNAL_SYSTEM_WINDOW` 往里建 task，普通 App 的 `NEW_TASK` 跳转会被拒并**回落到默认屏**（框架日志 `Launch on display check: denied`） | 建屏用 `TRUSTED`；逃逸只能事后救援（搬 task 回来） |
| 关窗后 task 迁到主屏 | `PUBLIC` 屏被 `release()` 时系统把 task 迁到默认屏 | 释放前先 `am force-stop`；业务上改成「关窗=释放+按 App 记住状态」 |
| 点击隔一次失效 | 缺 `VIRTUAL_DISPLAY_FLAG_OWN_FOCUS(1<<14)`，每次注入触摸都引发跨屏焦点搬迁 | 建屏带上 |
| uhid 真键鼠建了但不生效 | 缺 `VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH(1<<6)` → 无 DisplayViewport → `InputDevice::updateEnabledState()` 直接 `enable=false` | 建屏带上 |
| uhid 设备建了、`getevent` 看得到，App 收不到 | `InputReader` 在**设备出现的那一刻**按端口表决定它归哪块屏；先建设备后登记绑屏，第一个设备会漏绑 | 先 `addUniqueIdAssociationByPort` 再建设备，建完再登记一次 |
| 鼠标"用一会儿就失灵" | 注入侧 `lastMouseButtons`/`downTime` 是进程级状态，丢一次 `ACTION_UP` 就永久错位（此后不再发 `ACTION_DOWN`） | 按宿主的真实按键状态做**自愈**：重复 DOWN / hover 无按键 → 补收尾 |
| `setSurface(null)` 后再绑，永久黑窗 | SurfaceFlinger 不再合成该 layer（layer/buffer 都在） | 挂起用 alpha/INVISIBLE，不动 Surface |
| 搬 task 的命令怎么都不生效 | `cmd activity display move-stack` 的第一个参数是 **root task id**（传 task id → `Unknown rootTaskId`）；`am stack move` **不存在**；`am stack move-task <task> <stack>` 传垃圾 id 也 rc=0 | 从 `dumpsys` 取 `rootTaskId=`，且**搬完再 dump 一次确认** |
| 部分 ROM 上按键"时好时坏" | 窗口焦点被系统置 false 时，按键在进 `dispatchKeyEvent` 之前就被 `ViewRootImpl` 丢弃（`Dropping event (no window focus)`） | 别只靠键盘做唯一入口，给非键盘通道（广播/托盘） |
| 拖窗口把 flash 写爆 | 会话落盘要「签名变化 + 去抖 + 最小间隔」，否则拖拽每帧都在写 prefs | 700ms 去抖 + 两次写 ≥3s + `apply()` |

---

## 8. 已知限制 / 下一步

- **逃逸无法根治**：个别 App 的内部跳转就是会无视副屏；现在靠「救援搬回 + 失败则收回」兜底。
- **挂起态不跨宿主进程存活**：宿主重启后只能靠「按 App 记住的档案/几何」重建。
- **uhid 窗口化虚拟屏的定位**：uhid 鼠标是**全局相对指针**，窗口模型里拿不到绝对坐标，
  所以默认用注入通道做绝对定位；uhid 只在需要真 HID 语义时按 App 选用。
- **输入法**：guest 里的中文输入仍靠「宿主侧输入框 + 剪贴板」转发，未做 `InputConnection` 桥接。
- **音频**：未做（guest 音频仍走手机默认路由）。
- **性能**：延迟主要在整机刷新率与合成链。

---

## 9. 与 scrcpy 的关系

本项目的输入注入语义、uhid 设备构造、虚拟屏 flags 大量参照 [scrcpy](https://github.com/Genymobile/scrcpy)
的 server 实现（`Controller.injectTouch`、`UhidManager`、`NewDisplayCapture`）。
差别在于：scrcpy 面向「整块屏」，本项目面向「自绘桌面里的一个窗口」，
所以鼠标默认走注入通道做绝对定位，uhid 只作为可选档。

---

## 10. 相关项目

- **[androdesk](https://github.com/chendx-github/androdesk)** —— 同一套思路的桌面端移植：
  把 Android 上的 App 通过 USB + adb 显示成 PC 上的自绘窗口（C++/Qt6 + 设备端 app_process + H.264）。

## 11. 许可

暂未选择开源许可证（默认保留所有权利）。如需 MIT / Apache-2.0，改这一节即可。
