package com.macwin.app.server;

import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * shell 侧**全局热键**旁听：直接 read() 物理键盘的 evdev 节点，与窗口焦点完全无关。
 *
 * <p><b>为什么必须走内核旁听</b>：guest 屏（{@code FLAG_OWN_FOCUS} + 屏上有 focused window）持有键盘焦点时，
 * {@code InputDispatcher} 按 {@code FocusedDisplayId} 派发按键，宿主 {@code MainActivity.dispatchKeyEvent}
 * **一次都不会被调用**，Ctrl+Alt+Q 在进 App 之前就被 guest 吃掉；而且和弦是"撕开"的（CTRL 进得来、
 * ALT/Q 进不来），所以 {@code ScreenshotTool.isHotkey()} 永远凑不齐 meta。实测见
 * {@code .pi/specs/macdesk-screenshot-hotkey/evidence/s1-diagnosis.md}。evdev 在 InputDispatcher 上游，
 * 焦点在哪都能读到。
 *
 * <p><b>为什么不用 {@code getevent} 子进程</b>：uid 2000 可以直接 open/read {@code /dev/input/eventN}
 * （已实测），省一次 fork，也没有文本解析和 locale 依赖。只有**节点发现**在
 * {@code /proc/bus/input/devices} 读不到时才退回 {@code getevent -pl}（本机实测 shell 域读 /proc 被拒）。
 *
 * <p><b>为什么一个节点一条线程</b>：evdev 的 {@code read()} 是阻塞式的，一个线程没法同时等多个节点；
 * 阻塞读不轮询、不耗 CPU（进程可以睡）。
 *
 * <p>日志 tag {@value #TAG}，一律 {@code key=value}，验收锚点：
 * {@code hotkey: 扫描}、{@code hotkey: node=... ok=}、{@code hotkey: chord=screenshot}。
 */
final class HotkeyWatcher {

    static final String TAG = "MacDeskSvc";

    /** 命中回调。HotkeyWatcher 不认识 AIDL，由 {@link GuestUserService} 桥接给宿主。 */
    interface Listener {
        /** @param name 热键名，宿主按名字区分动作（当前只有 {@value #NAME_SCREENSHOT}）。 */
        void onHotkey(String name);
    }

    /** 截图热键的回调名，也是宿主日志里 {@code reason=...} 之外的唯一标识。 */
    static final String NAME_SCREENSHOT = "screenshot";

    private static final int EV_KEY = 1;
    private static final int KEY_Q = 16;
    private static final int KEY_LEFTCTRL = 29;
    private static final int KEY_RIGHTCTRL = 97;
    private static final int KEY_LEFTALT = 56;
    private static final int KEY_RIGHTALT = 100;

    /** 和弦窗口：从第一个修饰键按下到 Q 按下必须落在这个窗口内（防"按住 CTRL 很久后再按 Q"误触）。 */
    private static final long CHORD_WINDOW_MS = 800;
    /** 命中去抖：抖动/双份事件不双发（也挡住"同一物理按压被两个 fd 各读一次"）。 */
    private static final long DEBOUNCE_MS = 300;
    /** 重新扫描周期：键盘拔插/新节点靠它自愈。 */
    private static final long RESCAN_MS = 2000;

    /** 自家 uhid 虚拟键盘的 name 前缀（`Uhid.createKeyboard(..., "macdesk kb" + id)`）。 */
    private static final String OWN_NAME_PREFIX = "macdesk ";

    private static final Object lock = new Object();
    /** path → 正在读该节点的线程（线程退出时只在仍是自己时才移除）。 */
    private static final Map<String, Thread> readers = new LinkedHashMap<>();
    /** 打不开（权限/SELinux）的节点：记住，别每 2s 重试刷日志。 */
    private static final List<String> unreachable = new ArrayList<>();
    /** 已经打过“跳过”日志的节点：自家 uhid 会一直挂着，每 2s 扫一次不能刷屏。 */
    private static final java.util.Set<String> skipLogged = new java.util.HashSet<>();

    private static boolean running;
    /** 每次 start/stop +1。旧线程（还阻塞在 read 里）醒来发现代数变了就直接退出，不会重复处理事件。 */
    private static long generation;
    private static Listener sink;
    private static Thread scanner;
    /** 上一次扫描结果的指纹，只在节点集合变化时打日志（避免每 2s 刷一行）。 */
    private static String lastScan;
    /** 上一次“没有可读节点”时的状态指纹（同样只在变化时打）。 */
    private static String lastEmpty;

    private HotkeyWatcher() {
    }

    /**
     * 幂等启动。重复调用只更新回调。
     *
     * <p>关闭开关 {@code debug.macdesk.hotkey=0}：现场要一键关掉旁听时用（不用重编）。
     */
    static void start(Listener l) {
        synchronized (lock) {
            sink = l;
            if (running) return;
            if (sysPropInt("debug.macdesk.hotkey", 1) == 0) {
                Log.i(TAG, "hotkey: 未启动 ok=false reason=debug.macdesk.hotkey=0");
                return;
            }
            running = true;
            final long gen = ++generation;
            Thread t = new Thread(() -> scanLoop(gen), "hk-scan");
            t.setDaemon(true);
            scanner = t;
            t.start();
        }
    }

    /**
     * 停止旁听。**不 close 读线程的 fd**：在 Linux 上关闭另一个线程正阻塞 read 的 fd 行为不可靠
     * （read 会一直挂着直到该节点再来事件）。改为"代数作废 + daemon 线程"，旧线程一旦醒来就自行退出，
     * 事件不会再被处理，也不会和新的读线程重复触发。
     */
    static void stop() {
        synchronized (lock) {
            if (!running) return;
            running = false;
            generation++;
            sink = null;
            readers.clear();
            unreachable.clear();
            skipLogged.clear();
            scanner = null;
            lastScan = null;
            lastEmpty = null;
            lock.notifyAll();          // 扫描线程可能正 wait 在 2s 周期里
            Log.i(TAG, "hotkey: 已停止");
        }
    }

    // ------------------------------------------------------------ 扫描（节点发现）

    /**
     * 周期性扫描节点并为新节点起读线程。**热插拔**：拔掉的节点线程自己退出（read 报错/EOF），
     * 插上的节点下一轮被发现；读失败还会立刻叫醒这一轮（不白等 2s）。
     */
    private static void scanLoop(long gen) {
        while (true) {
            List<Node> nodes;
            String source;
            try {
                Scan s = discover();
                nodes = s.nodes;
                source = s.source;
            } catch (Throwable t) {
                Log.w(TAG, "hotkey: 扫描异常 " + t);
                nodes = new ArrayList<>();
                source = "error";
            }
            String sig = source + " n=" + nodes.size() + " [" + join(nodes) + "]";
            if (!sig.equals(lastScan)) {
                lastScan = sig;
                Log.i(TAG, "hotkey: 扫描 source=" + source + " nodes=" + nodes.size()
                        + " [" + join(nodes) + "]");
            }
            int started = 0;
            synchronized (lock) {
                if (!running || generation != gen) return;
                for (Node n : nodes) {
                    if (readers.containsKey(n.path) || unreachable.contains(n.path)) continue;
                    // 线程名带节点号（内核 comm 只留 15 字符，所以用短名 hk-eventN），
                    // ps -AT / dumpsys 里能直接对上是哪个节点在占着 fd
                    Thread t = new Thread(() -> readLoop(n, gen),
                            "hk-" + n.path.substring(n.path.lastIndexOf('/') + 1));
                    t.setDaemon(true);
                    readers.put(n.path, t);
                    t.start();
                    started++;
                }
                // 一个可用节点都没有 = 旁听等于没开（权限被拒/没有物理键盘）。如实记一行 ok=false，
                // 但不退出循环：键盘（或权限）后来变好时能自己恢复。
                if (started == 0 && readers.isEmpty()) {
                    String empty = "unreachable=" + unreachable.size() + " scanned=" + nodes.size();
                    if (!empty.equals(lastEmpty)) {
                        lastEmpty = empty;
                        Log.i(TAG, "hotkey: node=- ok=false reason=没有可读的键盘节点 " + empty);
                    }
                }
            }
            if (!waitRescan(RESCAN_MS, gen)) return;
        }
    }

    /** 等下一轮扫描；返回 false = 已停止（或用 notify 提前唤醒）。 */
    private static boolean waitRescan(long ms, long gen) {
        long deadline = SystemClock.uptimeMillis() + ms;
        synchronized (lock) {
            while (running && generation == gen) {
                long left = deadline - SystemClock.uptimeMillis();
                if (left <= 0) return true;
                try {
                    lock.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return false;
    }

    /** 一次扫描的结果（source 只用于日志对账）。 */
    private static final class Scan {
        final String source;
        final List<Node> nodes;

        Scan(String source, List<Node> nodes) {
            this.source = source;
            this.nodes = nodes;
        }
    }

    /** 一个可读的键盘节点。 */
    private static final class Node {
        final String path;
        final String name;

        Node(String path, String name) {
            this.path = path;
            this.name = name;
        }

        @Override
        public String toString() {
            return path + "=" + name;
        }
    }

    private static Scan discover() {
        // 真机上 shell 域读不到 /proc/bus/input/devices（本机实测 shell 也是 Permission denied），
        // 只能走 getevent -pl；debug.macdesk.hotkey_src=getevent 可强制走兜底路径（真机复验/对账用）。
        if (!"getevent".equals(sysProp("debug.macdesk.hotkey_src", ""))) {
            List<Node> nodes = fromProcBusInputDevices();
            if (nodes != null) return new Scan("/proc/bus/input/devices", nodes);
        }
        return new Scan("getevent -pl", fromGetevent());
    }

    /**
     * 主路径：解析 {@code /proc/bus/input/devices}（块结构，KEY 能力是十六进制位图）。
     *
     * @return null = 读不到（本机实测 shell 域 {@code Permission denied}），调用方退回 getevent。
     */
    private static List<Node> fromProcBusInputDevices() {
        StringBuilder text = new StringBuilder();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(new FileInputStream("/proc/bus/input/devices")))) {
            String line;
            while ((line = r.readLine()) != null) text.append(line).append('\n');
        } catch (Throwable t) {
            // 正常路径（SELinux 挡住 /proc）：不打日志，否则每 2s 一行噪音；退化结果由 scanLoop 打。
            return null;
        }

        List<Node> out = new ArrayList<>();
        String name = null;
        String handlers = null;
        String keyBits = null;
        for (String line : text.toString().split("\n")) {
            if (line.isEmpty()) {
                addProcBlock(out, name, handlers, keyBits);
                name = null;
                handlers = null;
                keyBits = null;
                continue;
            }
            if (line.startsWith("N: Name=")) name = unquote(line.substring("N: Name=".length()).trim());
            else if (line.startsWith("H: Handlers=")) handlers = line.substring("H: Handlers=".length()).trim();
            else if (line.startsWith("B: KEY=")) keyBits = line.substring("B: KEY=".length()).trim();
        }
        addProcBlock(out, name, handlers, keyBits);   // 文件末尾没有空行时的最后一块
        return out;
    }

    private static void addProcBlock(List<Node> out, String name, String handlers, String keyBits) {
        if (name == null || handlers == null || keyBits == null) return;
        int i = handlers.indexOf("event");
        if (i < 0) return;
        int end = i + "event".length();
        while (end < handlers.length() && Character.isDigit(handlers.charAt(end))) end++;
        if (end == i + "event".length()) return;
        Node n = new Node("/dev/input/" + handlers.substring(i, end), name);
        boolean hasCtrl = hasKeyBit(keyBits, KEY_LEFTCTRL) || hasKeyBit(keyBits, KEY_RIGHTCTRL);
        boolean hasAlt = hasKeyBit(keyBits, KEY_LEFTALT) || hasKeyBit(keyBits, KEY_RIGHTALT);
        if (eligible(n, hasKeyBit(keyBits, KEY_Q), hasCtrl, hasAlt)) out.add(n);
    }

    /** /proc 位图里某 keycode 是否置位：word 是十六进制、空格分隔、**最高位字在最左**。 */
    private static boolean hasKeyBit(String keyBits, int code) {
        String[] words = keyBits.trim().split("\\s+");
        int idx = words.length - 1 - (code / 64);
        if (idx < 0 || idx >= words.length) return false;
        try {
            long word = Long.parseUnsignedLong(words[idx], 16);
            return (word & (1L << (code % 64))) != 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 兜底：解析 {@code getevent -pl}（Uhid.nodeOf() 用的就是这条，shell 域可用）。 */
    private static List<Node> fromGetevent() {
        List<Node> out = new ArrayList<>();
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder("/system/bin/getevent", "-pl");
            pb.redirectErrorStream(true);
            p = pb.start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String dev = null;
            String name = null;
            boolean hasQ = false, hasCtl = false, hasAlt = false;
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.startsWith("add device")) {
                    flushGetevent(out, dev, name, hasQ, hasCtl, hasAlt);
                    int i = line.indexOf("/dev/input/");
                    dev = i >= 0 ? line.substring(i).trim() : null;
                    name = null;
                    hasQ = hasCtl = hasAlt = false;
                } else if (dev == null) {
                    continue;
                } else if (line.startsWith("name:")) {
                    name = unquote(line.substring("name:".length()).trim());
                } else if (line.startsWith("KEY (")) {
                    // 能力表：`KEY (0001): KEY_ESC KEY_1 ...`，长表会折行，续行只有 key 名
                    hasQ |= hasWord(line, "KEY_Q");
                    hasCtl |= hasWord(line, "KEY_LEFTCTRL") || hasWord(line, "KEY_RIGHTCTRL");
                    hasAlt |= hasWord(line, "KEY_LEFTALT") || hasWord(line, "KEY_RIGHTALT");
                } else if (!line.isEmpty() && !line.contains(":")
                        && (line.startsWith("KEY_") || line.contains("KEY_"))) {
                    hasQ |= hasWord(line, "KEY_Q");
                    hasCtl |= hasWord(line, "KEY_LEFTCTRL") || hasWord(line, "KEY_RIGHTCTRL");
                    hasAlt |= hasWord(line, "KEY_LEFTALT") || hasWord(line, "KEY_RIGHTALT");
                }
            }
            flushGetevent(out, dev, name, hasQ, hasCtl, hasAlt);
            p.waitFor();
        } catch (Throwable t) {
            Log.i(TAG, "hotkey: 节点发现失败 ok=false source=getevent -pl reason=" + t);
        } finally {
            if (p != null) p.destroy();
        }
        return out;
    }

    private static void flushGetevent(List<Node> out, String dev, String name,
                                      boolean hasQ, boolean hasCtl, boolean hasAlt) {
        if (dev == null || name == null) return;
        Node n = new Node(dev, name);
        if (eligible(n, hasQ, hasCtl, hasAlt)) out.add(n);
    }

    private static boolean hasWord(String line, String word) {
        for (String w : line.split("[\\s:]+")) if (word.equals(w)) return true;
        return false;
    }

    /** 只认能产出完整和弦的键盘：有 Q、有 CTRL、有 ALT，且不是自家 uhid 虚拟键盘。 */
    private static boolean eligible(Node n, boolean hasQ, boolean hasCtl, boolean hasAlt) {
        if (n.name.startsWith(OWN_NAME_PREFIX)) {
            // 不过滤就会回环：宿主往 guest 注入 Q → 自己旁听到 → 再触发一次热键
            boolean first;
            synchronized (lock) {
                first = skipLogged.add(n.path);
            }
            if (first) Log.i(TAG, "hotkey: 跳过 node=" + n.path + " name=" + n.name + " reason=自家 uhid");
            return false;
        }
        return hasQ && hasCtl && hasAlt;
    }

    private static String unquote(String s) {
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) return s.substring(1, s.length() - 1);
        return s;
    }

    private static String join(List<Node> nodes) {
        StringBuilder sb = new StringBuilder();
        for (Node n : nodes) {
            if (sb.length() > 0) sb.append(',');
            sb.append(n);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ 读节点 + 组合键状态机

    private static boolean isActive(long gen) {
        synchronized (lock) {
            return running && generation == gen;
        }
    }

    /**
     * 读一个节点直到出错/被停止。**优雅降级**：打不开就记 {@code hotkey: node=... ok=false reason=...}
     * 并把这个节点拉黑（不每 2s 重试），绝不抛异常、绝不阻塞服务（线程是 daemon）。
     */
    private static void readLoop(Node node, long gen) {
        Thread self = Thread.currentThread();
        final int recBytes = recordBytes();
        try (FileInputStream in = new FileInputStream(node.path)) {
            Log.i(TAG, "hotkey: node=" + node.path + " name=" + node.name
                    + " ok=true fmt=" + recBytes + "B uid=" + android.os.Process.myUid());
            byte[] buf = new byte[recBytes];
            ByteBuffer bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
            // 每节点独立状态机：三个键必须来自同一个节点，两个设备各按一半不算和弦
            Chord chord = new Chord();
            while (isActive(gen)) {
                int got = readFully(in, buf);
                if (got < recBytes) {
                    Log.i(TAG, "hotkey: node=" + node.path + " ok=false reason=EOF got=" + got);
                    break;
                }
                int type = bb.getShort(recBytes - 8) & 0xffff;
                if (type != EV_KEY) continue;
                int code = bb.getShort(recBytes - 6) & 0xffff;
                int value = bb.getInt(recBytes - 4);
                if (chord.key(code, value, SystemClock.uptimeMillis(), node.path)) {
                    fire(NAME_SCREENSHOT, node);
                }
            }
        } catch (java.io.FileNotFoundException e) {
            // 打不开 = 权限/SELinux 挡住：拉黑，别每轮重试刷日志（磁盘/权限后来变了就靠重启服务恢复）
            Log.i(TAG, "hotkey: node=" + node.path + " name=" + node.name + " ok=false reason="
                    + e.getClass().getSimpleName() + " " + e.getMessage());
            synchronized (lock) {
                unreachable.add(node.path);
            }
        } catch (Throwable t) {
            // 读中断/节点被拔：不拉黑，扫描线程会重新打开它（热插拔恢复）
            Log.i(TAG, "hotkey: node=" + node.path + " name=" + node.name + " ok=false reason="
                    + t.getClass().getSimpleName() + " " + t.getMessage());
        } finally {
            synchronized (lock) {
                if (readers.get(node.path) == self) readers.remove(node.path);
                lock.notifyAll();      // 读线程没了 → 叫扫描线程立刻重扫（热插拔 ≤ 一轮，不等满 2s）
            }
        }
    }

    /** 读满一条记录；EOF 返回已读字节数（调用方按 "&lt; recBytes" 判定断流）。 */
    private static int readFully(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n <= 0) return off;
            off += n;
        }
        return off;
    }

    /**
     * Linux {@code input_event} 结构体大小：64 位 24B，32 位 16B（timeval 跟着指针宽度走）。
     * 字段位置按"结构体末尾往前 8/6/4 字节"取，两个宽度通用（type@-8, code@-6, value@-4）。
     */
    private static int recordBytes() {
        try {
            Class<?> c = Class.forName("android.os.Process");
            java.lang.reflect.Method m = c.getDeclaredMethod("is64Bit");
            m.setAccessible(true);
            return ((Boolean) m.invoke(null)) ? 24 : 16;
        } catch (Throwable ignore) {
        }
        return android.os.Build.SUPPORTED_64_BIT_ABIS.length > 0 ? 24 : 16;
    }

    private static void fire(String name, Node node) {
        Listener l;
        synchronized (lock) {
            l = sink;
        }
        Log.i(TAG, "hotkey: chord=" + name + " keys=ctrl+alt+q node=" + node.path
                + " dev=" + node.name + " ctrl=1 alt=1 code=" + KEY_Q);
        if (l != null) l.onHotkey(name);
    }

    /**
     * 单设备的和弦状态机。
     *
     * <p>防误触规则（对应验收负样本）：单按 Q / 单按 CTRL / 单按 ALT / CTRL+Q / ALT+Q 都不触发；
     * 只认 Q 的**上升沿**；{@code value=2}（autorepeat）完全丢弃（长按不连发）；命中后锁死，
     * 必须 CTRL/ALT/Q **全部抬起**才重新武装（按住不放不会再触发）。
     */
    private static final class Chord {
        private boolean ctrlL, ctrlR, altL, altR, q;
        private long chordStartMs;
        private long lastFireMs;
        private boolean armed = true;

        /** @return true = 本次事件构成一次完整命中（只在 Q 的上升沿返回）。 */
        boolean key(int code, int value, long nowMs, String node) {
            if (value != 0 && value != 1) return false;
            boolean down = value == 1;
            boolean isCtl = code == KEY_LEFTCTRL || code == KEY_RIGHTCTRL;
            boolean isAlt = code == KEY_LEFTALT || code == KEY_RIGHTALT;
            boolean isQ = code == KEY_Q;
            if (!isCtl && !isAlt && !isQ) return false;

            boolean hadModifier = ctrl() || alt();
            if (code == KEY_LEFTCTRL) ctrlL = down;
            else if (code == KEY_RIGHTCTRL) ctrlR = down;
            else if (code == KEY_LEFTALT) altL = down;
            else if (code == KEY_RIGHTALT) altR = down;
            else q = down;
            // 和弦起点 = 第一个修饰键按下；不依赖 SYN 事件（有节点会丢 SYN）
            if (!hadModifier && (ctrl() || alt())) chordStartMs = nowMs;

            boolean fire = false;
            if (isQ && down && armed && ctrl() && alt()) {
                long sinceStart = nowMs - chordStartMs;
                long sinceFire = nowMs - lastFireMs;
                if (sinceStart > CHORD_WINDOW_MS) {
                    Log.i(TAG, "hotkey: 忽略 name=" + NAME_SCREENSHOT + " node=" + node
                            + " reason=和弦超窗口 dt=" + sinceStart + "ms");
                } else if (sinceFire < DEBOUNCE_MS) {
                    Log.i(TAG, "hotkey: 忽略 name=" + NAME_SCREENSHOT + " node=" + node
                            + " reason=去抖 dt=" + sinceFire + "ms");
                } else {
                    lastFireMs = nowMs;
                    armed = false;
                    fire = true;
                }
            }
            if (!armed && !ctrl() && !alt() && !q) armed = true;
            return fire;
        }

        private boolean ctrl() {
            return ctrlL || ctrlR;
        }

        private boolean alt() {
            return altL || altR;
        }
    }

    /** 读系统属性 int（A/B 开关统一走这里，和 GuestUserService.propInt 同款）。 */
    private static int sysPropInt(String key, int def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getDeclaredMethod("getInt", String.class, int.class);
            get.setAccessible(true);
            return (Integer) get.invoke(null, key, def);
        } catch (Throwable t) {
            return def;
        }
    }

    private static String sysProp(String key, String def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getDeclaredMethod("get", String.class, String.class);
            get.setAccessible(true);
            return String.valueOf(get.invoke(null, key, def));
        } catch (Throwable t) {
            return def;
        }
    }
}
