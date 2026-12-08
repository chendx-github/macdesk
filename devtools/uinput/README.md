# 真硬件级触摸注入（复现厂商防误触）

## 为什么需要

`adb shell input tap` 和 `InputManager.injectInputEvent` 都是 **可信注入**：
事件绕过物理设备路径，HyperOS 的边缘防误触不一定介入，
所以"用 adb 点底部一切正常"不能证明真手指也没问题。

设备上的实测证据：

| 窗口 | 位置 | 说明 |
|---|---|---|
| `AntiMistakeTouchView` | 物理屏幕**最底 20px**（横屏时 frame=[0,1060][2400,1080]） | `NOT_TOUCHABLE`，alpha=0.70，`touchOcclusionMode=USE_OPACITY`，`miuiFlags=BOOST_RT` |
| `GestureStubLeft/Right` | 左/右边缘 42px，且只覆盖中段 216~864 | 全面屏返回手势桩 |
| `mist` 内核模块 | `/sys/module/mist/parameters/mist_set_uid` | 按 uid 过滤物理触摸屏边缘事件；**注入事件不经过它** |

SELinux（Enforcing）禁止 shell 写 `/dev/input/event*`（`sendevent` 被 denied），
所以只能用 **uinput**。

## 两条可行路子

### 1. 设备自带的 `uinput` 命令（推荐，已验证能造出真实设备）

`/system/bin/uinput` 是 `app_process` 跑 `/system/framework/uinput.jar` 的包装脚本，
原生做 ioctl。它吃 **evemu** 格式（JSON 格式实测不注册设备，别用）。

evemu 行序固定：`N, I, P, B, A, L, S, E`

```
N: mdtouch                      # 设备名
I: 0018 1234 5678 0001          # bus(BUS_I2C=0x18) vid pid version，全 hex
P: 01 00 00 00 00 00 00 00      # input props 位图（INPUT_PROP_DIRECT=bit0）
B: 00 01                        # EV_SYN 位图
B: 01 <96 bytes hex>            # EV_KEY 位图（BTN_TOUCH=0x14a → 第41字节 bit2）
B: 03 <8 bytes hex>             # EV_ABS 位图（ABS_MT_POSITION_X=0x35 等）
A: <code hex> <min> <max> <fuzz> <flat> <resolution>   # min/max 是十进制
E: <sec.usec> <type hex> <code hex> <value 十进制>       # 事件行，时间戳驱动调度
```

要点：
- **type/code 是 hex，value 是十进制**（写 `ffffffff` 会报 not a valid integer of base 10；`-1` 要写成 `-1`）
- 首个事件的时间戳要推到 **≥0.8s**，否则 InputReader 还没完成设备分类，事件被丢
- 只有 `P:` 行的 props 实测**没有生效**（设备被分类成 `MOUSE | TOUCHPAD` 而非 TOUCHSCREEN），
  要绝对坐标触摸还需解决这点
- 进程退出即销毁设备，所以要留一个晚时间戳（如 `E: 4.000000 ...`）把设备撑住，
  期间可用 `dumpsys input | grep mdtouch` 确认
- 校验方式：`dumpsys input` 里出现 `Device NN: mdtouch` + `Sources:` 就是真设备

### 2. 自己写 Go 二进制做 uinput ioctl

`/dev/uinput` shell 可打开（shell 在 uhid 组），但：

- `android.system.Os` / `libcore.io.Libcore.os` 只有 `ioctlInt(fd, cmd)` **两参数版**，
  没法给 `UI_SET_*BIT` 传参数 → Java 走不通
- Go 交叉编译可行：`GOOS=linux GOARCH=arm64 CGO_ENABLED=0 go build`
- ioctl 编码（踩过坑）：
  - `UI_SET_EVBIT=_IOW('U',100,int)=0x40045564`，KEYBIT=101，RELBIT=102，**ABSBIT=103=0x40045567**，**MSCBIT=104=0x40045568**，**PROPBIT=110=0x4004556e**
  - `UI_DEV_SETUP=_IOW('U',3,struct uinput_setup)=0x40585503`（size 92）
  - `UI_ABS_SETUP=_IOW('U',4,struct uinput_abs_setup)=0x401c5504`（size 28）
  - `UI_DEV_CREATE=_IO('U',1)=0x5501`
- 实测：`UI_SET_*BIT` 与 `UI_ABS_SETUP` 返回 0，但 `UI_DEV_SETUP` 与 `UI_DEV_CREATE` 都 EINVAL
  （legacy `write(uinput_user_dev)` 各种 size 也 EINVAL）→ 该内核的 uinput 入口可能只认
  AOSP 工具走的那条路，继续排查前先优先用方法 1

## 用法

```sh
python3 mdcinject.py cal          # 两点校准（看应用侧收到的逻辑坐标）
python3 mdcinject.py tap 16 1075  # 单击逻辑坐标（内部换算到设备自然坐标）
```

配合 App 的输入诊断 HUD：

```sh
adb shell am broadcast -a com.macwin.app.DEBUG --ez input_diag true
adb shell am broadcast -a com.macwin.app.DEBUG --ez probe true
```
