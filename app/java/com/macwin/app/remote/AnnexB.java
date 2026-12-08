package com.macwin.app.remote;

import java.nio.ByteBuffer;

/**
 * H.264 码流的 Annex-B（起始码 {@code 00 00 00 01}）处理。
 *
 * <p>为什么需要它：Android 的 MediaCodec 编码器按文档给 Annex-B，但"码流封装不确定"是已知风险
 * （R1 设计风险表 R7）—— 少数厂商实现给的是 AVCC（4 字节长度前缀 NAL），直接喂给解码器会看到
 * {@code no start code} 或整屏黑。这里做两件事：
 * <ul>
 *   <li>{@link #splitCsd}：把 SPS+PPS 拆成 {@code csd-0}/{@code csd-1}（解码器 configure 只认这个）。</li>
 *   <li>{@link #ensure}：帧数据没有起始码时按"4 字节长度前缀"展开成 Annex-B；看不懂就原样返回，
 *       绝不猜（猜错就是把好码流改坏）。</li>
 * </ul>
 */
final class AnnexB {

    private AnnexB() {
    }

    /** 起始码长度：{@code 00 00 00 01} = 4，{@code 00 00 01} = 3，没有 = 0。 */
    static int startCodeLength(byte[] b, int off) {
        if (off + 4 <= b.length && b[off] == 0 && b[off + 1] == 0
                && b[off + 2] == 0 && b[off + 3] == 1) {
            return 4;
        }
        if (off + 3 <= b.length && b[off] == 0 && b[off + 1] == 0 && b[off + 2] == 1) {
            return 3;
        }
        return 0;
    }

    /**
     * 把 CSD 拆成两段（每段都带 4 字节起始码）。
     *
     * @return {@code [csd0, csd1]}；{@code null} = 没有起始码，调用方应改走"当第一帧喂入"
     */
    static byte[][] splitCsd(byte[] csd) {
        int[] starts = nalOffsets(csd);
        if (starts == null) return null;
        byte[] nal0 = withStartCode(csd, starts[0], starts.length > 1 ? starts[1] : csd.length);
        if (starts.length < 2) {
            // 只有一个 NAL（正常不会发生）：全给 csd-0，csd-1 留一个空 NAL，免得 configure 报缺键
            return new byte[][]{nal0, new byte[]{0, 0, 0, 1}};
        }
        // csd-1 = PPS 及其后的所有 NAL（极少数流会有更多参数集，拼在一起不违约）
        byte[] csd1 = withStartCode(csd, starts[1], csd.length);
        return new byte[][]{nal0, csd1};
    }

    /**
     * 帧数据保证是 Annex-B。
     *
     * @return 原数组（已经是 Annex-B，或格式看不懂）或新构造的 Annex-B 数组
     */
    static byte[] ensure(byte[] data) {
        if (data == null || data.length == 0) return data;
        if (startCodeLength(data, 0) > 0) return data;
        // 先验证"4 字节长度前缀"能正好铺满整段；铺不满说明不是这个格式，原样返回交给解码器
        int off = 0;
        int nals = 0;
        while (off + 4 <= data.length) {
            int n = readInt(data, off);
            if (n <= 0 || off + 4 + n > data.length) return data;
            off += 4 + n;
            nals++;
        }
        if (off != data.length || nals == 0) return data;
        ByteBuffer buf = ByteBuffer.allocate(data.length + 4 * nals);
        off = 0;
        while (off + 4 <= data.length) {
            int n = readInt(data, off);
            buf.put(new byte[]{0, 0, 0, 1});
            buf.put(data, off + 4, n);
            off += 4 + n;
        }
        byte[] out = new byte[buf.position()];
        buf.flip();
        buf.get(out);
        return out;
    }

    /**
     * 这一帧里是否含 IDR（NAL unit type 5）。
     *
     * <p>为什么宿主必须自己算：包头里<b>没有</b> key 标志（R4 决定不把它放进包格式，见
     * {@code RemoteVideo} 类注释），而"新解码器喂进去的第一帧必须是 IDR"是硬要求。
     * 先喂 P 帧会让 MediaCodec 停在"等同步点"状态：既不吐输出，也不把输入缓冲还回来，
     * 于是后面的 IDR 连缓冲都抢不到 → 画面永久黑（实测：{@code decoded=0 size=-1x-1}，
     * 而设备侧明明发出了 {@code encoder idr}）。
     *
     * <p>不自研熵解码：只看 NAL 头第一个字节的低 5 位（5 = IDR slice）。
     */
    static boolean isIdr(byte[] data) {
        if (data == null || data.length < 5) return false;
        byte[] b = ensure(data);   // 先统一成 Annex-B：AVCC（长度前缀）的实现也要能认出来
        int[] offs = nalOffsets(b);
        if (offs == null) return false;
        for (int off : offs) {
            int head = off + startCodeLength(b, off);
            if (head < b.length && (b[head] & 0x1f) == 5) return true;
        }
        return false;
    }

    private static int readInt(byte[] b, int off) {
        return ((b[off] & 0xff) << 24) | ((b[off + 1] & 0xff) << 16)
                | ((b[off + 2] & 0xff) << 8) | (b[off + 3] & 0xff);
    }

    /** 每个 NAL 的起始偏移（指向起始码第一个字节）；一个都没有返回 null。 */
    private static int[] nalOffsets(byte[] b) {
        int[] tmp = new int[8];
        int n = 0;
        int i = 0;
        while (i + 3 <= b.length) {
            int sc = startCodeLength(b, i);
            if (sc > 0) {
                if (n == tmp.length) {
                    int[] bigger = new int[tmp.length * 2];
                    System.arraycopy(tmp, 0, bigger, 0, n);
                    tmp = bigger;
                }
                tmp[n++] = i;
                i += sc;
            } else {
                i++;
            }
        }
        if (n == 0) return null;
        int[] out = new int[n];
        System.arraycopy(tmp, 0, out, 0, n);
        return out;
    }

    /** 把 {@code b[from..to)} 规整成"4 字节起始码 + NAL 净荷"。 */
    private static byte[] withStartCode(byte[] b, int from, int to) {
        int sc = startCodeLength(b, from);
        int payload = from + sc;
        byte[] out = new byte[4 + (to - payload)];
        out[3] = 1;
        System.arraycopy(b, payload, out, 4, to - payload);
        return out;
    }
}
