package com.macwin.app.remote;

import android.util.Log;

/**
 * 控制命令分发：全部是<b>文本行</b>（人能读、能 grep、出问题可以手工 {@code nc} 复现），
 * 每行必有且只有一条 {@code OK ...} / {@code ERR ...} 应答（{@code ROLE input} 那条流例外：
 * 成功不回应答，见 {@link RemoteMain.Replies}）。
 *
 * <p>本轮（R4 硬化）实现的命令：
 * <pre>
 *   PING  [ts]                                  → OK pong &lt;nanoTime&gt; [ts]
 *   OPEN  &lt;winId&gt; &lt;w&gt; &lt;h&gt; &lt;dpi&gt; &lt;pkg&gt; &lt;activity&gt; [userId]
 *                                               → OK open &lt;id&gt; display=&lt;n&gt; [reused=1]（规格一致则复用，变则重建）
 *   LAUNCH &lt;winId&gt;                             → OK launch（force-stop + am start，真·重启 App）
 *   CLOSE &lt;winId&gt;                              → OK close（挂起：不杀进程、不释放屏，与 Qt 版同语义）
 *   STOP  &lt;winId&gt;                              → OK stop（先 force-stop 屏上 App 再释放屏，避免 task 被迁主屏）
 *   KEYFRAME &lt;winId&gt;                           → OK keyframe（主动要 IDR：首帧/丢帧恢复/解码器重建）
 *   BITRATE &lt;winId&gt; &lt;bps&gt;                      → OK bitrate（动态码率 1.5–12 Mbps）
 *   VIDEOQ &lt;frames&gt;                            → OK videoq（每连接缓冲帧数 1–8）
 *   RESUME &lt;winId&gt;                             → OK resume（解除挂起，帧率回 30fps）
 *   DPI   &lt;winId&gt; &lt;dpi&gt;                        → OK dpi
 *   RESIZE &lt;winId&gt; &lt;w&gt; &lt;h&gt; &lt;dpi&gt;              → OK resize（真重建编码器 + 重发 CSD；失败已回滚并回 ERR）
 *   ROTATE &lt;winId&gt; &lt;-1|0|1&gt;                    → OK rotate（-1=跟随 App / 0=竖屏 / 1=横屏，命令串同宿主）
 *   TEXT  &lt;winId&gt; &lt;b64utf8&gt;                    → OK text（KeyCharacterMap 注入；CJK 等回 ERR）
 *   TAP   &lt;winId&gt; &lt;x&gt; &lt;y&gt;                       → OK tap（注入一次按下-抬起）
 *   TOUCH &lt;winId&gt; &lt;act 0=down/1=move/2=up&gt; &lt;x&gt; &lt;y&gt; [downTime] → OK touch（真实拖动走这条）
 *   MULTI &lt;winId&gt; &lt;act 0/1/2/5/6&gt; &lt;actionIndex&gt; [downTime] &lt;id:x:y&gt;… → OK multi（多指）
 *   MOUSE &lt;winId&gt; &lt;act 0..4&gt; &lt;x&gt; &lt;y&gt; &lt;btnState&gt; &lt;meta&gt; &lt;vs&gt; &lt;hs&gt; → OK mouse（hover/down/up/move/scroll）
 *   KEY   &lt;winId&gt; &lt;act 0=down/1=up&gt; &lt;keyCode&gt; [meta] [repeat] → OK key
 *   LIST                                        → OK list | &lt;win&gt; &lt;w&gt;x&lt;h&gt;@&lt;dpi&gt; &lt;pkg&gt; &lt;displayId&gt; ...
 *   ICON  &lt;pkg&gt;                                → OK icon &lt;pkg&gt; &lt;bytes&gt; &lt;png base64&gt;
 *   APPS  [offset] [limit]                      → OK apps &lt;total&gt; &lt;next|-1&gt; &lt;rec&gt;…（见 {@link RemoteApps#page}）
 *   AUDIO on|off                                → OK audio on|off（全局音频：一台设备一路，走独立端口 27933）
 *   AUDIOSTAT                                   → OK audiostat enabled=.. conns=.. frames=..（对账用）
 * </pre>
 * 命令尾部可带 {@code seq=<n>}（宿主加的，本类已由 {@link RemoteMain#stripSeq} 剥掉），应答由
 * {@link RemoteMain.Replies} 原样回显。
 *
 * <p>本轮（remote parity T01）新补：{@code RESIZE}（走 {@link RemoteScreen#resize} 的整笔事务）与
 * {@code TEXT}（{@link RemoteInject#text}）；第二批 8.2 再补 {@code ROTATE}（{@link RemoteScreen#rotate}）。
 * 仍裁掉不做的：{@code STOPALL}/{@code PARAM}/{@code KMODE}/
 * {@code MMODE}/Clip/Uhid 全族。
 * {@code MULTI} 的 act 是 <b>MotionEvent 原值</b>（5/6），不是宿主接口的 3/4：取反只在宿主一处，
 * 见 {@link RemoteInject#touchMulti} 的注释。
 */
final class RemoteCtl {

    private static final String TAG = "MacDeskRemote";

    static void handle(String line, RemoteMain.Replies out) throws Exception {
        String[] p = line.split(" ");
        switch (p[0]) {
            case "PING":
                // 回显宿主时间戳：宿主用它估 clockOffset（本轮没视频，先保留协议形状，接视频时才用得上）
                out.send(p.length >= 2
                        ? "OK pong " + System.nanoTime() + " " + p[1]
                        : "OK pong " + System.nanoTime());
                break;

            case "OPEN": {
                int id = Integer.parseInt(p[1]);
                int w = Integer.parseInt(p[2]);
                int h = Integer.parseInt(p[3]);
                int dpi = Integer.parseInt(p[4]);
                String pkg = p[5];
                String act = p[6];
                int user = p.length > 7 ? Integer.parseInt(p[7]) : 0;
                if ("-".equals(act) || act.isEmpty()) {
                    // 宿主只知道包名时由设备侧解析入口（主机没有目标设备的包清单）
                    String resolved = RemoteScreen.resolveActivity(pkg);
                    if (resolved == null) {
                        out.send("ERR open 解析不到启动 Activity pkg=" + pkg);
                        break;
                    }
                    act = resolved;
                }

                RemoteScreen sc;
                boolean reused = false;
                // 查重 → 建屏 → 入表 必须在同一个原子段里：
                // ① 非原子时另一条连接可能拿到 vd=null / displayId=-1 的半成品屏（TAP 注入到 -1、DPI 在
                //    vd.resize 上 NPE、LIST 报 display=-1）；
                // ② 两条连接同时 OPEN 同一 winId 会各建一块 VirtualDisplay，后写覆盖先写 → 前一块永久泄漏。
                // R3 是单连接顺序执行，看不出来；R6 的多窗口 + 重连重叠必现。
                synchronized (RemoteMain.class) {
                    RemoteScreen existing = RemoteMain.SCREENS.get(id);
                    if (existing != null && existing.matches(w, h, dpi, pkg, act, user)) {
                        // 规格一致：复用这块屏（断连宽限期内宿主会为持久化窗口重发 OPEN），
                        // 必须解挂起 + 重新拉 App，否则拿到的是"关窗挂起"留下的死屏
                        existing.setSuspended(false);
                        sc = existing;
                        reused = true;
                    } else {
                        if (existing != null) {
                            // 规格变了：先释放旧的再建新的 —— 同时留两个 VirtualDisplay 会互相抢 task
                            Log.i(TAG, "OPEN 规格变化 → 释放旧屏 win=" + id);
                            RemoteMain.SCREENS.remove(id);
                            existing.stopApps();
                            existing.release();
                        }
                        RemoteScreen fresh = new RemoteScreen(id, w, h, dpi, pkg, act, user);
                        try {
                            fresh.start();
                        } catch (Throwable t) {
                            // 半途失败必须把资源和登记一起收掉，否则残留一块没人管的虚拟屏
                            fresh.release();
                            Log.e(TAG, "OPEN 失败 win=" + id + " " + w + "x" + h + " pkg=" + pkg, t);
                            out.send("ERR open " + t.getClass().getSimpleName()
                                    + " " + RemoteMain.oneLine(t.getMessage()));
                            return;
                        }
                        RemoteMain.SCREENS.put(id, fresh);
                        sc = fresh;
                    }
                }

                // 拉 App 放在原子段外：am start -W 冷启动是几百毫秒到几秒，占着锁会把别的窗口/别的连接全堵住
                RemoteScreen.Sh r = sc.launch();
                if (!r.ok()) {
                    // App 没起来必须回 ERR 并收掉屏：否则宿主拿到"建屏成功"，用户看到空白窗口且没有错误线索
                    // （R6 点设备 tab 里的 App 时这是最常见的失败：包名不存在 / 被 SELinux 拒）
                    Log.w(TAG, "OPEN launch 失败 win=" + id + " " + r.describe());
                    removeScreen(id, sc);
                    sc.stopApps();
                    sc.release();
                    out.send("ERR open launch " + r.describe());
                    break;
                }
                // 首帧自检：App 已经在屏上了，编码器若还是不出 CSD，就换软件编码器重建屏并重新拉起 App。
                // 真机上"控制面/部署/输入全通、就是没画面"的断点就是这里（硬件编码器静默不工作 →
                // VD 输出面没消费者 → SF 不合成 → 这块屏 state OFF、screencap 只有几十字节）。
                // 即便回退后仍无帧也回 OK（屏和编码器都在，后面内容一上来还可能自己恢复），但日志里是 ERR。
                // 复用屏且 CSD 早就有（重连常见）时跳过：那说明编码器一直在出帧，不要去等/不要去回退。
                if (sc.csd() == null) {
                    String noCsd = sc.ensureFrames();
                    if (noCsd != null) {
                        Log.w(TAG, "OPEN 无首帧 win=" + id + " display=" + sc.displayId
                                + " encoder_csd=0 reason=" + noCsd);
                    }
                }
                Log.i(TAG, "OPEN 建屏 win=" + id + " display=" + sc.displayId
                        + " " + w + "x" + h + "@" + dpi + " pkg=" + pkg + "/" + act + " user=" + user
                        + " reused=" + (reused ? 1 : 0)
                        + " sink=" + sc.sinkMode()
                        + " csd=" + (sc.csd() == null ? 0 : sc.csd().length));
                out.send("OK open " + id + " display=" + sc.displayId
                        + (reused ? " reused=1" : ""));
                break;
            }

            case "LAUNCH": {
                int id = Integer.parseInt(p[1]);
                RemoteScreen sc = screenOrErr(id, out);
                if (sc == null) break;
                RemoteScreen.Sh r = sc.restart();
                if (!r.ok()) {
                    out.send("ERR launch " + r.describe());
                    break;
                }
                out.send("OK launch " + id + " display=" + sc.displayId);
                break;
            }

            case "CLOSE": {
                int id = Integer.parseInt(p[1]);
                // 挂起而不是销毁：屏一 release，里面的 task 会被系统迁到主屏（"App 跑到手机上"）
                RemoteScreen sc = screenOrErr(id, out);
                if (sc == null) break;
                sc.setSuspended(true);
                out.send("OK close " + id + " display=" + sc.displayId + " suspended=1");
                break;
            }

            case "DPI": {
                int id = Integer.parseInt(p[1]);
                RemoteScreen sc = screenOrErr(id, out);
                if (sc == null) break;
                sc.setDpi(Integer.parseInt(p[2]));
                out.send("OK dpi " + id + " " + sc.dpi);
                break;
            }

            case "RESIZE": {
                // 协议：RESIZE <win> <w> <h> <dpi>（dpi 缺失时沿用当前值，兼容只改像素的调用方）
                // 为什么要有这条命令：远端窗口拖角改尺寸是“本机/远端逐行一致”的那一项，
                // 设备侧必须真重建编码器并重发 CSD；不允许回一个“假 OK”（屏改了但不再出帧）。
                int id = Integer.parseInt(p[1]);
                RemoteScreen sc = screenOrErr(id, out);
                if (sc == null) break;
                int w = Integer.parseInt(p[2]);
                int h = Integer.parseInt(p[3]);
                int dpi = p.length > 4 ? Integer.parseInt(p[4]) : sc.dpi;
                long t0 = System.currentTimeMillis();
                int gen0 = sc.csdGeneration();
                String err = sc.resize(w, h, dpi);
                if (err != null) {
                    // 回滚已经在 resize 里做完（含 key=value 日志）；这里只把原因带给宿主，
                    // 宿主据此降级 REOPEN —— 不能把 ERR 当“命令没执行”就不管窗口几何。
                    out.send("ERR resize " + id + " reason=" + err
                            + " cur=" + sc.w + "x" + sc.h + "@" + sc.dpi);
                    break;
                }
                out.send("OK resize " + id + " " + sc.w + "x" + sc.h + "@" + sc.dpi
                        + " display=" + sc.displayId
                        + " csd_resend=" + (sc.csdGeneration() > gen0 ? 1 : 0)
                        + " cost_ms=" + (System.currentTimeMillis() - t0));
                break;
            }

            case "ROTATE": {
                // 协议：ROTATE <win> <-1|0|1>（-1=跟随 App / 0=竖屏 / 1=横屏）
                // 为什么要有这条命令：面板“方向”三档对本机/远端必须逐行一致，而方向只能在**对端那块屏**上改
                // （宿主侧改的是自己的窗口管理器，跟 VirtualDisplay 的 rotation 是两件事）。
                int id = Integer.parseInt(p[1]);
                RemoteScreen sc = screenOrErr(id, out);
                if (sc == null) break;
                int mode;
                try {
                    mode = Integer.parseInt(p[2]);
                } catch (Throwable t) {
                    out.send("ERR rotate " + id + " 缺方向（用法：ROTATE <win> <-1|0|1>）");
                    break;
                }
                if (mode < -1 || mode > 1) {
                    out.send("ERR rotate " + id + " 方向只接受 -1|0|1 got=" + mode);
                    break;
                }
                RemoteScreen.Rot r = sc.rotate(mode);
                if (!r.ok) {
                    // 不能回“假 OK”：宿主面板的方向三档会因此停在错误的档位上（而屏根本没转）
                    out.send("ERR rotate " + id + " mode=" + mode + " reason=" + r.reason
                            + " display=" + sc.displayId);
                    break;
                }
                // via 回给宿主：cmd=按这块屏的口径真转了，settings=整机降级（ROM 裁掉 cmd window 时）
                out.send("OK rotate " + id + " mode=" + mode + " display=" + sc.displayId
                        + " via=" + r.via);
                break;
            }

            case "TEXT": {
                // 协议：TEXT <win> <b64utf8>（标准 Base64，NO_WRAP；不包任何分隔符 → 不会有空格断词）
                int id = Integer.parseInt(p[1]);
                RemoteScreen sc = screenOrErr(id, out);
                if (sc == null) break;
                if (p.length < 3 || p[2].isEmpty()) {
                    out.send("ERR text " + id + " reason=empty");
                    break;
                }
                String s;
                try {
                    s = new String(android.util.Base64.decode(p[2], android.util.Base64.DEFAULT),
                            java.nio.charset.StandardCharsets.UTF_8);
                } catch (Throwable t) {
                    out.send("ERR text " + id + " reason=b64_decode_failed");
                    break;
                }
                int events = RemoteInject.text(sc.displayId, s);
                if (events == RemoteInject.TEXT_UNMAPPABLE) {
                    // CJK/emoji 在 VIRTUAL_KEYBOARD 的 KeyCharacterMap 上没有键序列：如实回 ERR，
                    // 不假装注入过（否则用户只看到“发了但屏上什么都没出”）。
                    out.send("ERR text " + id + " reason=unmappable chars=" + s.length());
                    break;
                }
                if (events < 0) {
                    out.send("ERR text " + id + " reason=unavailable");
                    break;
                }
                if (events == 0) {
                    // 有键序列但一条都没被窗口消费：屏上没有可派发的输入目标
                    out.send("ERR text " + id + " reason=no_input_target");
                    break;
                }
                out.send("OK text " + id + " chars=" + s.length() + " events=" + events + " ok=1");
                break;
            }

            case "TAP": {
                int id = Integer.parseInt(p[1]);
                RemoteScreen sc = screenOrErr(id, out);
                if (sc == null) break;
                float x = Float.parseFloat(p[2]);
                float y = Float.parseFloat(p[3]);
                boolean ok = RemoteInject.tap(sc.displayId, x, y);
                // ok=0 的含义是"事件没能被窗口消费（injectInputEvent 同步模式返回 false）"，
                // 不是"命令没执行"。屏还没有 App 前台/没有可派发的窗口时 ok=0 是预期。
                Log.i(TAG, "tap win=" + id + " display=" + sc.displayId + " x=" + x + " y=" + y
                        + " ok=" + (ok ? 1 : 0) + (ok ? "" : " reason=no_input_target"));
                // 注入失败也回 OK（协议上这条命令执行完了），但把 ok=0 带回去让宿主能感知
                out.send("OK tap " + id + " ok=" + (ok ? 1 : 0));
                break;
            }

            case "TOUCH": {
                int id = Integer.parseInt(p[1]);
                RemoteScreen sc = screenOrErr(id, out);
                if (sc == null) break;
                int action = Integer.parseInt(p[2]);
                float x = Float.parseFloat(p[3]);
                float y = Float.parseFloat(p[4]);
                // downTime 可选：宿主不传就是 0（服务端用当前 uptime），与 Qt 版同义
                long downTime = p.length > 5 ? Long.parseLong(p[5]) : 0L;
                boolean ok = RemoteInject.touch(sc.displayId, action, x, y, downTime);
                // 抬手后把默认屏焦点要回来（见 RemoteScreen.nudgeDefaultFocus 的注释）：
                // 注入会让 ATM 的 focusedTask 回到虚拟屏，不拉回来的话手机上全面屏手势会失效
                if (ok && action == 2) sc.nudgeDefaultFocus();
                out.send("OK touch " + id + " act=" + action + " ok=" + (ok ? 1 : 0));
                break;
            }

            case "MULTI": {
                int id = Integer.parseInt(p[1]);
                RemoteScreen sc = screenOrErr(id, out);
                if (sc == null) break;
                int action = Integer.parseInt(p[2]);
                int actionIndex = Integer.parseInt(p[3]);
                int arg = 4;
                long downTime = 0L;
                // 第 5 个参数可能是不含冒号的 downTime，也可能是第一个 id:x:y（Qt 版两种写法都有）
                if (p.length > arg && p[arg].indexOf(':') < 0) {
                    downTime = Long.parseLong(p[arg]);
                    arg++;
                }
                int n = Math.max(0, p.length - arg);
                int[] ids = new int[n];
                float[] xs = new float[n];
                float[] ys = new float[n];
                for (int i = 0; i < n; i++) {
                    String[] f = p[arg + i].split(":");
                    if (f.length < 3) {
                        out.send("ERR multi 指针格式应为 id:x:y got=" + p[arg + i]);
                        return;
                    }
                    ids[i] = Integer.parseInt(f[0]);
                    xs[i] = Float.parseFloat(f[1]);
                    ys[i] = Float.parseFloat(f[2]);
                }
                boolean ok = RemoteInject.touchMulti(sc.displayId, action, actionIndex,
                        ids, xs, ys, downTime);
                if (ok && action == 2) sc.nudgeDefaultFocus();
                out.send("OK multi " + id + " act=" + action + " n=" + n
                        + " ok=" + (ok ? 1 : 0));
                break;
            }

            case "MOUSE": {
                int id = Integer.parseInt(p[1]);
                RemoteScreen sc = screenOrErr(id, out);
                if (sc == null) break;
                int action = Integer.parseInt(p[2]);
                float x = Float.parseFloat(p[3]);
                float y = Float.parseFloat(p[4]);
                int btn = p.length > 5 ? Integer.parseInt(p[5]) : 0;
                int meta = p.length > 6 ? Integer.parseInt(p[6]) : 0;
                float vs = p.length > 7 ? Float.parseFloat(p[7]) : 0f;
                float hs = p.length > 8 ? Float.parseFloat(p[8]) : 0f;
                boolean ok = RemoteInject.mouse(sc.displayId, action, x, y, btn, meta, vs, hs);
                if (ok && action == 2) sc.nudgeDefaultFocus();
                out.send("OK mouse " + id + " act=" + action + " ok=" + (ok ? 1 : 0));
                break;
            }

            case "KEY": {
                int id = Integer.parseInt(p[1]);
                RemoteScreen sc = screenOrErr(id, out);
                if (sc == null) break;
                int action = Integer.parseInt(p[2]);
                int keyCode = Integer.parseInt(p[3]);
                int meta = p.length > 4 ? Integer.parseInt(p[4]) : 0;
                int repeat = p.length > 5 ? Integer.parseInt(p[5]) : 0;
                boolean ok = RemoteInject.key(sc.displayId, action, keyCode, meta, repeat);
                out.send("OK key " + id + " keyCode=" + keyCode + " action=" + action
                        + " ok=" + (ok ? 1 : 0));
                break;
            }

            case "BITRATE": {
                int id = Integer.parseInt(p[1]);
                RemoteScreen sc = screenOrErr(id, out);
                if (sc == null) break;
                int actual = sc.setBitrate(Integer.parseInt(p[2]));
                out.send("OK bitrate win=" + id + " bps=" + actual);
                break;
            }

            case "VIDEOQ": {
                int actual = RemoteVideo.setQueueFrames(Integer.parseInt(p[1]));
                out.send("OK videoq frames=" + actual);
                break;
            }

            case "KEYFRAME": {
                int id = Integer.parseInt(p[1]);
                RemoteScreen sc = screenOrErr(id, out);
                if (sc == null) break;
                sc.requestKeyFrame();
                out.send("OK keyframe " + id + " csd="
                        + (sc.csd() == null ? 0 : sc.csd().length)
                        + " conns=" + RemoteVideo.connCount());
                break;
            }

            case "RESUME": {
                int id = Integer.parseInt(p[1]);
                RemoteScreen sc = screenOrErr(id, out);
                if (sc == null) break;
                sc.setSuspended(false);
                // 挂起期间编码器没重建，不会有新 CSD；但解码器可能已经被宿主重建，补一个 IDR 保首帧
                sc.requestKeyFrame();
                out.send("OK resume " + id + " display=" + sc.displayId);
                break;
            }

            case "STOP": {
                int id = Integer.parseInt(p[1]);
                RemoteScreen sc = screenOrErr(id, out);
                if (sc == null) break;
                // 顺序不能反：先 force-stop 屏上的 App，再释放屏（PUBLIC 屏 release 会把 task 迁到主屏）。
                // 即使 force-stop 非 0 也要把屏放掉：宁可 task 迁主屏，也不能泄漏 VirtualDisplay
                // （R6 反复开关窗口，泄漏是累积的）。
                RemoteScreen.Sh r = sc.stopApps();
                removeScreen(id, sc);
                sc.release();
                Log.i(TAG, "STOP win=" + id + " display=" + sc.displayId + " " + r.describe());
                out.send("OK stop " + id + " display=" + sc.displayId
                        + " force_stop_rc=" + r.rc + " screens=" + screenCount());
                break;
            }

            case "ROT": {
                // 廉价旋转查询：只读本进程 DisplayManager 的缓存值（几微秒、应答 ~20 字节）。
                // 宿主原来每 2s 跑一次 `dumpsys display`（手机上 fork 一个 sh + 6.2KB 输出），
                // 实测那是"一开窗口就掉 USB 链路"的主因；这条命令是它的替代品。
                int wid;
                try {
                    wid = Integer.parseInt(p[1]);
                } catch (Throwable t) {
                    out.send("ERR rot 参数不对");
                    break;
                }
                RemoteScreen sc = screenOrErr(wid, out);
                if (sc == null) break;
                out.send("OK rot " + wid + " " + sc.currentRotation());
                break;
            }

            case "DIAG": {
                // 一行设备侧状态（编码器/CSD/输出面/帧数）。某些 ROM 上 Log.i 进不了 logcat，
                // "ctl 全通但 0 帧"时只能靠这条查询拿现场。
                int dwin;
                try {
                    dwin = Integer.parseInt(p[1]);
                } catch (Throwable t) {
                    out.send("ERR diag 参数不对");
                    break;
                }
                RemoteScreen sc = screenOrErr(dwin, out);
                if (sc == null) break;
                out.send("OK diag " + sc.diag());
                break;
            }

            case "AUDIO": {
                // 协议：AUDIO on|off —— 设备级全局音频（REMOTE_SUBMIX 没有 display 维度，一台设备只能一路）。
                // 必须幂等：宿主看门狗会周期性地重复发同一个方向（见 RemoteAudio.enable 的注释）。
                String mode = p.length > 1 ? p[1] : "";
                if ("on".equals(mode)) {
                    boolean ok = RemoteAudio.enable("ctl");
                    // 建不起来时回 ERR，宿主据此退避重试；不能回假 OK（看门狗会以为音频在跑）
                    out.send((ok ? "OK audio on " : "ERR audio on ") + RemoteAudio.state());
                } else if ("off".equals(mode)) {
                    RemoteAudio.disable("ctl");
                    out.send("OK audio off conns=" + RemoteAudio.connCount());
                } else {
                    out.send("ERR audio 用法：AUDIO on|off got=" + RemoteMain.oneLine(mode));
                }
                break;
            }

            case "AUDIOSTAT": {
                out.send("OK audiostat " + RemoteAudio.state());
                break;
            }

            case "LIST": {
                StringBuilder sb = new StringBuilder("OK list");
                synchronized (RemoteMain.class) {
                    for (RemoteScreen sc : RemoteMain.SCREENS.values()) {
                        sb.append(" | ").append(sc.winId).append(' ').append(sc.w).append('x')
                                .append(sc.h).append('@').append(sc.dpi).append(' ').append(sc.pkg)
                                .append(' ').append(sc.displayId);
                        if (sc.isSuspended()) sb.append(" suspended=1");
                    }
                }
                out.send(sb.toString());
                break;
            }

            case "APPS": {
                // 一页一问一答：宿主按 next 翻页直到 -1（80 个 App 也只是 4 页）。
                // 记录用 \u0001/\u0002 分隔（中文 label 里可能有空格），见 RemoteApps.FS/RS。
                int offset = 0, limit = RemoteApps.PAGE;
                try {
                    if (p.length > 1) offset = Integer.parseInt(p[1]);
                    if (p.length > 2) limit = Integer.parseInt(p[2]);
                } catch (Throwable t) {
                    // 参数不合法只回 ERR（不要让 dispatch 走 poisoned，把宿主的辅助控制面整条带走）
                    out.send("ERR apps 参数不合法（用法：APPS [offset] [limit]）");
                    break;
                }
                offset = Math.max(0, offset);
                limit = Math.max(1, Math.min(RemoteApps.MAX_PAGE, limit));
                java.util.List<RemoteApps.Entry> all = RemoteApps.list();
                String body = RemoteApps.page(all, offset, limit);
                out.send("OK apps " + body);
                Log.i(TAG, "APPS offset=" + offset + " limit=" + limit + " total=" + all.size()
                        + " bytes=" + ("OK apps ".length() + RemoteApps.pageBytes(body)));
                break;
            }

            case "ICON": {
                // 宿主设备 tab 的 App 网格逐个来要图标（一次一个包，串行）：这条流本来就是
                // 一行一问一答，批量并发只会把应答配错。
                if (p.length < 2 || p[1].isEmpty()) {
                    out.send("ERR icon 缺包名");
                    break;
                }
                String pkg = p[1];
                long t0 = System.currentTimeMillis();
                byte[] png = RemoteApps.iconPng(pkg);
                if (png == null) {
                    out.send("ERR icon pkg=" + pkg + "（取不到或超过 "
                            + RemoteApps.MAX_PNG_BYTES + " 字节）");
                    break;
                }
                out.send("OK icon " + pkg + " " + png.length + " "
                        + android.util.Base64.encodeToString(png, android.util.Base64.NO_WRAP));
                Log.i(TAG, "ICON pkg=" + pkg + " bytes=" + png.length
                        + " cost_ms=" + (System.currentTimeMillis() - t0));
                break;
            }

            default:
                Log.w(TAG, "未知命令: " + RemoteMain.oneLine(line));
                out.send("ERR unknown " + p[0]);
        }
    }

    /**
     * 取屏；没有就<b>干净地</b>回一行 ERR 并返回 null（调用方 {@code break}）。
     *
     * <p>为什么不抛异常："没有这块 winId" 是参数/时序问题，不是协议错位。抛异常会走到
     * {@link RemoteMain#dispatch} 的 poisoned 分支，把整条控制面连同所有屏一起断掉重连 ——
     * R6 多窗口下宿主对着一个已关掉的 winId 补发一条 TAP 就会触发，代价完全不成比例。
     */
    private static RemoteScreen screenOrErr(int winId, RemoteMain.Replies out) {
        RemoteScreen sc = screen(winId);
        if (sc == null) out.send("ERR noscreen win=" + winId + "（先 OPEN）");
        return sc;
    }

    private static RemoteScreen screen(int winId) {
        synchronized (RemoteMain.class) {
            return RemoteMain.SCREENS.get(winId);
        }
    }

    /** 只移除"还是这一块"的登记：并发下别把后来者建的新屏删掉。 */
    private static void removeScreen(int winId, RemoteScreen expect) {
        synchronized (RemoteMain.class) {
            if (RemoteMain.SCREENS.get(winId) == expect) RemoteMain.SCREENS.remove(winId);
        }
    }

    private static int screenCount() {
        synchronized (RemoteMain.class) {
            return RemoteMain.SCREENS.size();
        }
    }
}
