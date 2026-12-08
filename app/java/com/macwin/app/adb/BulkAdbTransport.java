package com.macwin.app.adb;

import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.util.Log;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.Locale;

/**
 * USB-OTG 的 {@link AdbTransport}：一条 {@link UsbDeviceConnection} 上的 adb bulk IN/OUT 端点。
 *
 * <p>协议与 TCP 完全同一套（R0 §1.1/§4）：{@link AdbConnection} 在本类之上跑 A_CNXN/A_AUTH/流复用，
 * 本类只做"字节进、字节出"。
 *
 * <p><b>为什么读要先落内部缓冲再交付</b>：{@link AdbConnection} 读包头时是"先读 1 个字节、
 * 再读剩下 23 个"，而 bulk 端点一次请求只能拿到"本次传输"的数据量。若直接把 1 字节的请求
 * 打到端点上，包头的其余 23 字节会留在端点 FIFO 里（某些 gadget 实现下还会被丢），
 * 所以这里每次都按 {@link #BULK_CHUNK} 读满一整块进 {@code rx}，调用方按需取 —— 短读、
 * 粘包、包头跨包都被消化在这一层。
 *
 * <p><b>为什么超时/拔出判据是"连续超时次数"</b>：Android 的 {@code bulkTransfer} 只用 -1 表示失败，
 * **无法区分超时与错误**（R0 §4）。TCP 有 FIN，拔出立刻 EOF；USB 没有，端点静默失败。
 * 所以按连续超时 {@link #MAX_IDLE_TIMEOUTS} 次判"设备可能已拔出"，否则断线后读线程会永远空转。
 * 前 1..N-1 次按"对端空闲"抛 {@link SocketTimeoutException}，与 TCP 的 SO_TIMEOUT 语义一致。
 */
public final class BulkAdbTransport implements AdbTransport {

    private static final String TAG = "MacDesk";

    /**
     * 单次 bulk 请求长度。adbd 的 USB 读缓冲是 16KB（AOSP adb 侧按 16384 读），
     * 超过这个量在部分 gadget 实现上会被拆得七零八落；写方向同样按它切。
     */
    public static final int BULK_CHUNK = 16 * 1024;

    /** 连续多少次"没有数据"算拔出：4 × 15s（空闲读超时）≈ 1 分钟静默。 */
    /**
     * 连续多少次"没有数据"算拔出。
     *
     * <p>为什么从 4 改到 20（2026-11-28 实测）：这条判据把"链路空闲"也算成"拔出"了。
     * 当时没开任何窗口、也没轮询命令，服务端本来就无话可说 —— 60s 静默后我们主动关了传输，
     * 日志里是 {@code bulk in 连续超时 4 次 ... last_good_ms_ago=60034}。真正的拔出由
     * {@code UsbManager} 的 detach 广播负责（DeviceRegistry 已经在处理），这里只需要一个
     * 最后兼作"读线程不能永远空转"的兼底值。
     */
    private static final int MAX_IDLE_TIMEOUTS = 20;

    /** IN 方向切片：降低 USBFS 在同一端点上反复取消/重提 URB 的频率。 */
    private static final int READ_SLICE_MS = 5000;
    /** OUT 方向仍用短切片，避免写端点阻塞时拖慢命令超时与关闭。 */
    private static final int WRITE_SLICE_MS = 100;

    /**
     * 已经攒到数据之后，为了"再多拿几个包"而等的时间上限（ms）。
     *
     * <p>只在显式打开 {@code debug.macdesk.usb_rd_accum_ms} 时使用；默认关闭该窗口，
     * 避免每读到一个整包就再提交一次很短的 IN URB。短窗口原本用于攒包降调用数，
     * 但 15 Pro 实测在高频重提下会读到损坏的 ADB 帧头。
     */
    private static final int OPPORTUNISTIC_MS = 2;

    // ---- 可调的切片时长（A/B 用）
    //
    // 为什么要做成 property：本文件读路径会在切片超时后取消一个**已提交的 IN URB**
    // （bulkTransfer 超时 = USBDEVFS_DISCARDURB），切片越短，空闲时取消越频繁，
    // 攒到数据后的 2ms 机会窗更密。成熟实现（cgutman/AdbLib 的 UsbChannel）用的是
    // UsbRequest.queue + requestWait，**不设超时、不取消 URB** —— 两者行为差异巨大，
    // 而“取消完又往同一个 fd 上继续传”正是我们怀疑会触发设备侧 gadget 复位（→ USB 重枚举
    // → 手机上重新授权）的地方。
    //
    // 测试：把 slice 调到远大于实际空闲时间，可显著降低 IN 方向取消频率：
    //   setprop debug.macdesk.usb_slice_ms 5000   （重启 App 生效）
    // 15 Pro 实测：默认旧值 100ms/2s 都复现帧错位；5000ms + accum_ms=0 连续高帧率运行数分钟未复现。
    private final int sliceMs;
    private final int oppMs;
    /** 出向连续这么多次"一片没进展"就判端点坏了（快速失败，交给上层重连）。 */
    private static final int OUT_DEAD_SLICES = 40;
    /** {@link #close()} 等"在飞传输"清空的上限；超时也要关（否则 fd 永久泄漏）。 */
    private static final int CLOSE_QUIESCE_MARGIN_MS = 1000;

    private final UsbDeviceConnection connection;
    private final UsbInterface adbInterface;
    private final UsbEndpoint in;
    private final UsbEndpoint out;
    private final String label;

    /** bulk 读缓冲：一次读满，调用方按需取走（见类注释）。 */
    private final byte[] rx = new byte[BULK_CHUNK];
    private int rxAvail;
    private int rxCursor;

    private int readTimeoutMs;
    private final int writeTimeoutMs;

    /**
     * 读请求单元（字节）：**必须整除或等于端点的 wMaxPacketSize**（高速 512）。
     *
     * <p>为什么（2026-11-28，电视 ADT-3 + 小米 15 Pro 实测）：{@code bulkTransfer} 走的是
     * usbfs 的 {@code USBDEVFS_BULK} ioctl，而内核 {@code proc_bulk()} 只在 URB **成功**时
     * 才 {@code copy_to_user}；超时被 cancel 时 {@code actual_length} 被丢弃、Java 层只拿到 -1。
     * 于是「请求 16KB、设备只填了 3KB 就停」这种事一旦发生，那 3KB 就**静默消失**，字节流随即错位。
     * 请求长度等于单包之后，URB 只可能在「收到一个完整包」或「零字节超时」两种情况下结束，
     * **不存在半满状态**，取消也就不可能丢字节。
     *
     * <p>可用 {@code debug.macdesk.usb_rd_unit} 覆盖（做 512 / 4096 / 16384 的 A/B），0 = 用端点值。
     */
    private final int readUnit;
    /**
     * 一次 {@link #fill()} 最多攒多久（ms）：攒满见好就交，不为凑满 16KB 而压延迟。
     * 可用 {@code debug.macdesk.usb_rd_accum_ms} 调（0 = 收到第一个包就交）。
     */
    private final int accumulateMs;

    /** 单次 transfer 的结果只留最近 32 条：出错时连同一行打出来，才分得清「设备没发」和「被取消」。 */
    private final int[] ring = new int[32];
    private int ringPos;
    private long sliceTimeoutsIn;    // 读方向一次空切片（-1 = URB 被取消）
    private long zlpIn;              // 读方向 ret==0（f_fs 的 ZLP，不是错误，但别和取消混计）
    private long sliceStallsOut;     // 写方向"一整片没进展"的出现次数（只观测，不判死）
    private long unitReads;
    private long bytesRead;
    private long lastDiagAt;
    private volatile long lastGoodAt;   // 最后一次拿到字节的时刻（判「设备是否还在发」）
    private volatile int lastRet;       // 最后一次 transfer 的返回值（0 = ZLP，-1 = 取消）

    private int idleTimeouts;
    private volatile boolean closed;

    /** 在飞 bulkTransfer 的计数（只保护"等它归零"这一步，不保护传输本身）。 */
    private final Object ioLock = new Object();
    private int inFlight;

    BulkAdbTransport(UsbDeviceConnection connection, UsbInterface adbInterface,
                     UsbEndpoint in, UsbEndpoint out, String label,
                     int readTimeoutMs, int writeTimeoutMs) {
        this.connection = connection;
        this.adbInterface = adbInterface;
        this.in = in;
        this.out = out;
        this.label = label;
        this.readTimeoutMs = readTimeoutMs;
        this.writeTimeoutMs = writeTimeoutMs;
        int unit = propInt("debug.macdesk.usb_rd_unit", 0);
        int epMax = in.getMaxPacketSize();
        if (unit <= 0) unit = epMax > 0 ? epMax : 512;
        // ★ 必须 ≤ 单包：请求一旦能跨多个包，时超被取消就又可能半满丢字节，「无损」就不成立了。
        //   要做 A/B 只能走下面这个「回到旧读法」的开关，不能靠调大 readUnit。
        if (epMax > 0 && unit > epMax) unit = epMax;
        if (propInt("debug.macdesk.usb_rd_legacy", 0) > 0) unit = BULK_CHUNK;   // 回滚：旧的一次 16KB
        this.readUnit = Math.max(1, Math.min(BULK_CHUNK, unit));
        this.sliceMs = Math.max(10, Math.min(5000,
                propInt("debug.macdesk.usb_slice_ms", READ_SLICE_MS)));
        this.oppMs = Math.max(1, propInt("debug.macdesk.usb_opp_ms", OPPORTUNISTIC_MS));
        // 不额外发短时 opportunistic IN 请求：那会频繁提交/取消 URB；15 Pro A/B 用 0ms
        // 后，5s 读 URB 切片在持续视频期间未再出现 ADB 帧错位。
        this.accumulateMs = Math.max(0, propInt("debug.macdesk.usb_rd_accum_ms", 0));
        Log.i(TAG, "usbadb: read unit=" + this.readUnit + " ep_max_packet=" + epMax
                + " accum_ms=" + this.accumulateMs + " slice_ms=" + this.sliceMs
                + " opp_ms=" + this.oppMs + " " + label);
    }

    /** 反射读系统属性（SDK stub 里没有 SystemProperties）：拿不到就用默认值。 */
    private static int propInt(String key, int def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getMethod("get", String.class, String.class);
            Object v = get.invoke(null, key, String.valueOf(def));
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (Throwable t) {
            return def;
        }
    }

    @Override
    public int read(byte[] buf, int off, int len) throws IOException {
        if (len <= 0) return 0;
        if (rxCursor >= rxAvail) fill();
        int n = Math.min(len, rxAvail - rxCursor);
        System.arraycopy(rx, rxCursor, buf, off, n);
        rxCursor += n;
        return n;
    }

    /**
     * 从端点攒一块进 {@code rx}；没有数据时按超时语义抛 {@link SocketTimeoutException}。
     *
     * <p>与旧实现的区别（每一条都对应一个实测过的失效模式）：
     * <ol>
     *   <li>请求长度＝单包（见 {@link #readUnit}），所以 URB 不会"半满被取消"、不会静默丢字节；</li>
     *   <li>收到短包 / 攒够时间预算就立刻交付，**不为了凑满 {@code rx} 而继续等** ——
     *       旧实现每次静默都用满 15s deadline，等于把"设备喘口气"放大成"读超时"；</li>
     *   <li>已经攒到字节时遇到空切片就马上返回，不再空转到 deadline。</li>
     * </ol>
     */
    private void fill() throws IOException {
        if (closed) throw new IOException("USB 连接已关闭 " + label);
        rxAvail = 0;
        rxCursor = 0;
        long deadline = System.currentTimeMillis() + Math.max(1, readTimeoutMs);
        long accDeadline = System.currentTimeMillis() + accumulateMs;
        int ret = -1;
        while (true) {
            int want = Math.min(readUnit, rx.length - rxAvail);
            long left = (int) Math.max(1L, deadline - System.currentTimeMillis());
            // 第一次没拿到数据时允许长等（设备只是在空闲）；已经有数据了就只"顺手再拿一点"，
            // 绝不能为了多凑几个包而把已经到手的数据压在本地（延迟与吞吐都会被拖死）。
            int slice = rxAvail > 0 ? Math.min(oppMs, (int) left)
                    : (int) Math.min(left, sliceMs);
            ret = transfer(in, rx, rxAvail, want, slice);
            push(ret);
            lastRet = ret;
            if (ret > 0) {
                rxAvail += ret;
                bytesRead += ret;
                unitReads++;
                idleTimeouts = 0;
                lastGoodAt = System.currentTimeMillis();
                // ① 缓冲区满了；② 短包（设备这一批写完了，再等就是白等）；③ 时间预算用完 →
                //    三种情况都立刻交付，让上层马上拿到数据。
                if (rxAvail >= rx.length) return;
                if (ret < want) return;
                if (System.currentTimeMillis() >= accDeadline) return;
                continue;
            }
            if (closed) throw new IOException("USB 连接已关闭 " + label);
            // 两种"这一段没拿到东西"要分开计：ret==0 是 ZLP（f_fs 对 maxpacket 整数倍写会补一个
            // 零长包，正常现象），ret<0 才是 URB 被超时取消（旧实现真丢字节就是这个窗口）。
            if (ret == 0) zlpIn++; else sliceTimeoutsIn++;
            if (rxAvail > 0) return;                    // 已经攒到东西就交，别空等
            if (System.currentTimeMillis() >= deadline) break;
        }
        idleTimeouts++;
        if (idleTimeouts >= MAX_IDLE_TIMEOUTS) {
            throw new IOException("bulk in 连续超时 " + idleTimeouts + " 次，目标设备可能已拔出 "
                    + "ret=" + ret + " " + diag() + " " + label);
        }
        throw new SocketTimeoutException("bulk in 超时 " + readTimeoutMs + "ms " + label
                + " idle=" + idleTimeouts + "/" + MAX_IDLE_TIMEOUTS + " " + diag());
    }

    private void push(int ret) {
        ring[ringPos & 31] = ret;
        ringPos++;
    }

    /**
     * 一行诊断：读方向最后一次超时到底长什么样。
     *
     * <p>为什么要它：现有日志只能证明"15s 没有任何一次 URB 成功"，分不清
     * 「设备发了但被取消丢掉」（ring 里会出现少量正值 + 大量 0/-1）与
     * 「设备根本没发」（ring 全是 0/-1、bytes 不涨）。
     */
    public String diag() {
        StringBuilder sb = new StringBuilder(128);
        sb.append("rd_unit=").append(readUnit)
                .append(" reads=").append(unitReads)
                .append(" bytes=").append(bytesRead)
                .append(" slice_to_in=").append(sliceTimeoutsIn)
                .append(" zlp_in=").append(zlpIn)
                // last_good_ms_ago 是分 (A)/(B) 的关键：≈15000 说明设备已经很久没发任何东西（B）；
                // ≈100 且 last_ret>0 说明我们刚刚还在收（(A) 丢末片 / 取消竞态）。
                .append(" last_good_ms_ago=").append(lastGoodAt == 0 ? -1
                        : (int) (System.currentTimeMillis() - lastGoodAt))
                .append(" last_ret=").append(lastRet)
                .append(" slice_stall_out=").append(sliceStallsOut)
                .append(" ring=[");
        int n = Math.min(8, ringPos);
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(',');
            sb.append(ring[(ringPos - n + i) & 31]);
        }
        sb.append(']');
        long now = System.currentTimeMillis();
        if (now - lastDiagAt > 5000L) {
            lastDiagAt = now;
            Log.i(TAG, "usbadb: " + sb + " " + label);
        }
        return sb.toString();
    }

    @Override
    public void write(byte[] data) throws IOException {
        if (closed) throw new IOException("USB 连接已关闭 " + label);
        int off = 0;
        while (off < data.length) {
            int len = Math.min(BULK_CHUNK, data.length - off);
            long deadline = System.currentTimeMillis() + Math.max(1, writeTimeoutMs);
            int written = 0;
            int slicesWithoutProgress = 0;
            while (written < len) {
                int left = (int) Math.max(1L, deadline - System.currentTimeMillis());
                int n = transfer(out, data, off + written, len - written,
                        Math.min(left, WRITE_SLICE_MS));
                if (n > 0) {
                    written += n;
                    slicesWithoutProgress = 0;
                    continue;
                }
                if (closed) throw new IOException("USB 连接已关闭 " + label);
                // 注意：**这里保留旧行为**（同一偏移重发，直到 writeTimeoutMs 用完）。
                // 之前想把它改为"连续两片没进展就判死"，审查指出那会把出向容忍度从 10s 降到
                // ~200ms：dex 推送/冷启动/大 IN 把我们这端打满时，adbd 短暂不读 USB 是正常的，
                // 误判会平白触发一次 heal（正是本次要减的现象）。理论上"写了半截才超时"会让重发
                // 造成重复字节，但那是未证实的次生风险，先只计数、留现场。
                if (++slicesWithoutProgress == 1 || slicesWithoutProgress % 20 == 0) {
                    sliceStallsOut++;
                    Log.w(TAG, "usbadb: bulk out 一片无进展 slices=" + slicesWithoutProgress
                            + " written=" + (off + written) + "/" + data.length + " " + label);
                }
                // 但也不能无限空转：端点被 halt / gadget 卡住时 bulkTransfer 会**立即**返回 -1，
                // 原来的写法会在 10s 里空转十几万次（实测 slice_stall_out=132527，白烧 CPU），
                // 而且这种状态自己好不了 —— 快速失败让上层重连（重连会走一次重新枚举才恢复）。
                if (slicesWithoutProgress >= OUT_DEAD_SLICES) {
                    throw new IOException("bulk out 端点无响应 slices=" + slicesWithoutProgress
                            + " written=" + (off + written) + "/" + data.length
                            + " " + diag() + " " + label);
                }
                if ((slicesWithoutProgress & 7) == 0) {
                    try {
                        Thread.sleep(1L);          // 空转时让出 CPU（不影响正常写：有进展就 reset）
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IOException("bulk out 被中断 " + label, ie);
                    }
                }
                if (System.currentTimeMillis() >= deadline) {
                    throw new IOException("bulk out 超时 written=" + (off + written)
                            + "/" + data.length + " " + diag() + " " + label);
                }
            }
            off += written;
        }
    }

    /**
     * 一次切片传输：登记"在飞"→ bulkTransfer → 销号。
     *
     * <p>为什么用锁而不是 AtomicInteger：{@link #close()} 要能 {@code wait} 到归零，
     * 归零与置 {@code closed} 必须在同一把锁里，否则"置 closed 之后又进来一个传输"会让等的人白等。
     */
    private int transfer(UsbEndpoint ep, byte[] data, int off, int len, int timeoutMs)
            throws IOException {
        synchronized (ioLock) {
            if (closed) throw new IOException("USB 连接已关闭 " + label);
            inFlight++;
        }
        try {
            return connection.bulkTransfer(ep, data, off, len, timeoutMs);
        } finally {
            synchronized (ioLock) {
                inFlight--;
                ioLock.notifyAll();
            }
        }
    }

    @Override
    public void close() {
        synchronized (ioLock) {
            if (closed) return;
            closed = true;
            // 切片超时后 bulkTransfer 才返回；等到它结束再 release，避免 close 与在途 URB 竞态。
            long deadline = System.currentTimeMillis() + sliceMs + CLOSE_QUIESCE_MARGIN_MS;
            while (inFlight > 0) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) break;
                try {
                    ioLock.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (inFlight > 0) {
                Log.w(TAG, "usbadb: close quiesce timeout in_flight=" + inFlight + " " + label);
            } else {
                Log.i(TAG, "usbadb: close quiesce ok=1 in_flight=0 " + label);
            }
        }
        // 顺序：先 releaseInterface 再 close(fd)。反向顺序（close 时接口仍被 claim）是设备侧
        // 复位/重枚举的已知诱因；release 失败通常意味着设备已经重枚举过（接口表已不在），
        // 这时 close 仍然必须做，否则 fd 永久泄漏 —— 所以失败只记日志，不跳过 close。
        boolean released = false;
        try {
            released = connection.releaseInterface(adbInterface);
            Log.i(TAG, "usbadb: release_interface ok=" + (released ? 1 : 0) + " " + label);
        } catch (Throwable e) {
            Log.w(TAG, "usbadb: release_interface ok=0 " + label + " err=" + e);
        }
        try {
            connection.close();
        } catch (Throwable e) {
            Log.w(TAG, "usbadb: usb_close ok=0 " + label + " err=" + e);
        }
        Log.i(TAG, "usbadb: transport close ok=1 released=" + (released ? 1 : 0) + " " + label);
    }

    @Override
    public String describe() {
        return label;
    }

    /** 握手成功后由 {@link AdbConnection} 把读超时从"握手超时"切到"空闲超时"。 */
    public void setReadTimeoutMs(int ms) {
        this.readTimeoutMs = ms;
    }

    /**
     * 组装 describe 串（VID/PID 与端点地址）：USB 没有 host:port，出问题时只能靠这几个字段定位。
     */
    static String label(UsbDevice device, UsbEndpoint in, UsbEndpoint out) {
        return String.format(Locale.US, "usb:%04x:%04x in=0x%02x out=0x%02x",
                device.getVendorId(), device.getProductId(),
                in.getAddress(), out.getAddress());
    }
}
