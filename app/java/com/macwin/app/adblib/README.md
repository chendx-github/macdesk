# adblib（vendored）

来源：<https://github.com/cgutman/AdbLib>（BSD-3-Clause，见同目录 `LICENSE`）
取用版本：`master` @ 2024-01-29；另参考其真机用户 <https://github.com/KhunHtHetNaing/ADB-OTG>（★1005，Android USB-OTG 上跑同一套）。

## 为什么 vendor 进来

本仓原先自研了 adb 的帧/认证/流复用（约 2000 行）。2026-11-29 决定换成这套成熟实现：
1356 行、纯 Java、零第三方依赖，且已被一个 ★1005 的真机项目验证过。

## 相比上游的改动（全部有注释标 `[MacDesk 补充]` / `[MacDesk]`）

| 文件 | 改动 | 原因 |
|---|---|---|
| 包名 | `com.cgutman.adblib` → `com.macwin.app.adblib` | 避免与外部依赖冲突 |
| `AdbStream` | 加 `getLocalId()` / `getRemoteId()` / `writeReadyFlag()` | 日志与「带超时的 open 判超时」需要 |
| `AdbConnection` | 加 `connect(long timeoutMs)` / `isConnected()` / `closeQuietly()` | 上游 `connect()` 是无限 `wait()`：对端 adbd 不回话时调用线程**永久挂死**，本仓必须能超时并报「等包头首字节超时」（DeviceRegistry 的静默熔断靠这个字符串识别） |
| `AdbConnection` | `open(String)` 加超时重载 `open(String, long)` | 同上：adbd 不回 A_OKAY 时 `stream.wait()` 也会挂死 |
| `AdbCrypto` | 加 `fromKeyPair(KeyPair, AdbBase64)` | 本仓密钥存在 `<filesDir>/adbkey`（自定义格式），不必为了适配写临时 DER 文件 |
| 新增 `AndroidBase64` | `AdbBase64` 的 Android 实现 | 上游把它抽成接口是为了能跑在 JVM 上 |

其余代码与上游逐行一致。

## 已知差异/注意

- 上游 `AdbMessage` 的校验和是 **adb 经典校验和（载荷字节逐个相加）**，不是 CRC32。
  自检脚本一开始用 CRC32，`validateMessage()` 判假后整包被丢弃，表现为「对端不回话」——踩过。
- 上游的 `AdbChannel.readx()` 是**阻塞**语义。本仓的字节管有读超时（TCP SO_TIMEOUT / USB 切片），
  所以 `AdbLibChannel` 会把 `SocketTimeoutException` 当「暂时没数据」继续等，只有真正的 EOF/错误才上抛
  （否则 AdbLib 的读线程一次空闲超时就退出了，连接看起来直接死掉）。

## 自检（不需要真手机）

```bash
CLASSPATH=$(pm path com.macwin.app | sed 's/package://') app_process /system/bin \
    com.macwin.app.adb.AdbLibSelfTest
```
起一个假 adbd（实现 CNXN/OPEN/OKAY/WRTE/CLSE），用本仓上层的 `AdbConnection`/`AdbStream` 跑两个用例：
① 读路径（shell 流读回 "hi"）② 写路径（写 "ping123" → 对端回显 → 读回）。最后一行 `SELFTEST DONE ok=1`。
