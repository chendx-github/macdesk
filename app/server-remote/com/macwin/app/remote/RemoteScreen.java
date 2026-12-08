package com.macwin.app.remote;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Display;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * 一块远端虚拟屏 + 它的 H.264 编码器 + 把 App 拉到这块屏上的能力。
 *
 * <p><b>像素路径</b>：由 {@link RemoteSink} 决定（{@code debug.macdesk.remote_sink} 三档）。默认 codec 档是把
 * {@code MediaCodec(enc).createInputSurface()} 那块 Surface 直接作为 {@code VirtualDisplay} 的输出面 ——
 * SurfaceFlinger 把这块屏合成进编码器输入队列，零拷贝；imagereader 档是诊断（只读帧不编码）；
 * gl 档是「VD → SurfaceTexture → EGL/GLES → 编码器输入面」（真机上绕开跨进程直接写 codec 输入面）。
 * 编码器吐出的 Annex-B 码流交给 {@link RemoteVideo} 分发（每连接一个"有界队列 + 丢最旧帧"的写线程，
 * 编码器回调线程<b>绝不</b>碰 socket：Qt 版在锁里直写，网络一慢就把编码器 drain 线程堵死，
 * MediaCodec 输出缓冲堆满后连 VD 合成一起卡）。
 *
 * <p><b>为什么挂起（CLOSE）不停编码器</b>：编码器输入 surface 一旦被 stop/release 就失效，
 * 之后再 {@code vd.setSurface(新 surface)} 会让 SurfaceFlinger 永久停止给这块屏合成（黑窗）。
 * 所以挂起只降帧率 + 丢帧，编码器与输入面全程保留。
 *
 * <p><b>建屏 + 编码器的顺序与回退</b>（真机上"屏建好了但一帧都不出"就是这里断的）：
 * {@code createEncoderByType → configure(COLOR_FormatSurface) → createInputSurface() → start()
 * → createVirtualDisplay(surface=输入面)}。顺序不能重排：VD 一建好就开始往输出面灌 buffer，
 * 编码器还没 start 的话生产者会被顶住。
 *
 * <p>硬件编码器（真机上的 {@code c2.qti.avc.encoder}）在 shell(uid 2000) 起的 app_process 里可能
 * <b>建得起来但一帧都不吐</b>：configure/start 全部成功，却永远没有 {@code INFO_OUTPUT_FORMAT_CHANGED}。
 * 此时这块 VD 的输出面没有消费者在拉帧，SurfaceFlinger 不合成它 → {@code dumpsys display} 里这块屏
 * {@code state OFF}、{@code screencap -d <id>} 只有几十字节、宿主永远黑窗。所以 App 拉起来之后等 CSD 有超时
 * （{@link #csdWaitMs()}，默认 2000ms），超时就<b>受控回退</b>到软件编码器
 * {@code c2.android.avc.encoder} 并重建 VD（再重新拉起 App），日志写
 * {@code encoder fallback from=… to=… reason=…}。
 *
 * <p><b>改尺寸（resize）是一整笔事务</b>（{@link #resize}）：建新编码器 → 新 sink 面接到 VD → 改尺寸 →
 * 放旧的一对 → 起新编码器 → <b>等新 CSD</b>。每一步失败都整体回滚到旧尺寸并回 ERR，
 * 不允许出现“resize 成功但再也不出帧”的假成功（那种假成功比直接报错难查一百倍）。
 *
 * <p>flag 取舍全是踩过的坑（与 MacDesk {@code GuestUserService} / Qt 版 {@code Screen.java} 一致）：
 * <ul>
 *   <li>{@code TRUSTED(1<<10)}：不加的话承载别人的 Activity 时，App 内部 {@code startActivity(NEW_TASK)}
 *       会被系统搬回主屏（"子页面逃逸"）。这是普通安装拿不到的签名级权限，也正是"必须由 shell 身份起
 *       独立的 app_process 进程"的根本原因。</li>
 *   <li>{@code SUPPORTS_TOUCH(1<<6)}：DisplayManagerService 只给 touch==TOUCH_VIRTUAL 的屏生成 DisplayViewport；
 *       没有 viewport，绑到这块屏的输入设备会被 InputReader 标成 Enabled:false。</li>
 *   <li>{@code OWN_FOCUS(1<<14)} / {@code OWN_DISPLAY_GROUP(1<<11)}：让这块屏自己持有焦点并自成一组，
 *       否则注入的点击会引发跨屏焦点搬迁（MacDesk 侧实测 4/8 → 8/8）。<b>代价</b>：部分 ROM 在这块屏
 *       持有焦点后不再重新断言默认屏的 focused task，默认屏的全面屏手势区就失效了 —— 所以**不能**靠
 *       去掉这一位来修（注入会回退到 4/8），而是开窗后用 {@code focusDefaultDisplay} 把焦点要回默认屏
 *       一次（见 {@link #focusDefaultDisplay}）。</li>
 *   <li>不设 {@code DESTROY_CONTENT_ON_REMOVAL}：release 前由调用方先 force-stop 屏上的包，
 *       与 Qt 版同序（先停 App 再放屏，避免 task 被迁到主屏）。</li>
 * </ul>
 */
final class RemoteScreen {

    private static final String TAG = "MacDeskRemote";

    /** VIRTUAL_DISPLAY_FLAG_TRUSTED：SDK stub 里是隐藏常量。 */
    private static final int FLAG_TRUSTED = 1 << 10;
    /** VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT：旋转随内容（App 请求横屏才会真的转）。 */
    private static final int FLAG_ROTATES_WITH_CONTENT = 1 << 7;
    /** VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH。 */
    private static final int FLAG_SUPPORTS_TOUCH = 1 << 6;
    /** VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP（API 33+）。 */
    private static final int FLAG_OWN_DISPLAY_GROUP = 1 << 11;
    /** VIRTUAL_DISPLAY_FLAG_OWN_FOCUS（API 34+）。 */
    private static final int FLAG_OWN_FOCUS = 1 << 14;

    /** 手势结束后要回默认屏焦点的最小间隔（900ms：一次手势常有几十个 MOVE，不可能每个都拉）。 */
    private static final long FOCUS_RETURN_MIN_MS = 900L;
    private volatile long lastFocusNudgeAt;

    final int winId;
    // 规格可变（RESIZE / DPI），所以不是 final
    volatile int w;
    volatile int h;
    volatile int dpi;

    final String pkg;
    final String activity;
    final int userId;

    VirtualDisplay vd;
    /**
     * VD 的 displayId（-1 = 还没建好）。
     *
     * <p>为什么是 volatile：OPEN 在支配锁里建屏后，其它连接（TAP/KEY/DPI/LIST）会在自己的线程上读它。
     * 普通字段跨线程读没有 happens-before，可能看到一个已发布但字段还是 -1 的屏（注入到 displayId=-1）。
     */
    volatile int displayId = -1;
    private volatile boolean suspended;
    private volatile boolean released;

    /** H.264 编码器：输入面由 {@link #sink} 喂，输出走 {@link RemoteVideo}。 */
    private MediaCodec codec;
    private Surface inputSurface;
    private HandlerThread codecThread;
    /**
     * 「VD 输出面 → 编码器输入面」这一跳（{@code debug.macdesk.remote_sink} 三档，见 {@link RemoteSink}）。
     * codec 档 = 现状（VD 直接合成进编码器输入面）；imagereader = 诊断；gl = scrcpy 那条路。
     */
    private RemoteSink sink;
    /** 当前编码器的名字（回退后是新名字）：日志与诊断行都带上它。 */
    private volatile String codecName = "-";
    /** 已经收到 {@code INFO_OUTPUT_FORMAT_CHANGED}（= 有 CSD，宿主才起得来解码器）。 */
    private volatile boolean csdReady;
    /** 编码器在吐 CSD 之前报错：等 CSD 的循环据此提前判失败，不必等满超时。 */
    private volatile boolean codecError;
    /** 0=按分辨率自动选码率；非 0=用户通过 BITRATE 命令指定的 bps，跨 RESIZE 保持。 */
    private volatile int bitrateOverrideBps;
    /** 最近一次的 SPS+PPS（Annex-B 拼接）：新视频连接必须先从它开始，否则解 P 帧全是错。 */
    private volatile byte[] csdCached;
    /**
     * CSD 代数：<b>每次编码器重建</b>（= 每次新的 {@code INFO_OUTPUT_FORMAT_CHANGED}）+1。
     *
     * <p>为什么需要它：换尺寸后 SPS/PPS 里的分辨率变了，宿主旧的解码器必须重新 configure。
     * 用“代数”而不是“每连接一次”做去重，{@link RemoteVideo} 才能判定“这份 CSD 是不是新的”
     * （见 {@code debug.macdesk.csd_regenerate}）。新值从 {@link #CSD_GEN_SEQ} 取（全局单调，理由见它）。
     */
    private volatile int csdGeneration;

    /**
     * CSD 代数的全局序号（每一块新屏、每一次编码器重建都取一个新值）。
     *
     * <p>为什么不能只在本实例里 {@code ++}：{@link RemoteVideo} 的 {@code CSD_GEN} 是按 <b>winId</b> 记的，
     * 而 STOP → OPEN 会给同一个 winId 造一块新屏（代数从 0 重新数）。于是“换屏后代数从 3 掉回 1”，
     * 写线程的 {@code sent < want} 判据永远不成立，只剩 CONFIG 广播那条路兜底 —— 广播一旦漏一次就是
     * 永久黑窗（那正是 {@code csd_regenerate} 要防的）。全局单调之后，新的一代一定比该 winId 上
     * 任何旧代数都大。
     */
    private static final java.util.concurrent.atomic.AtomicInteger CSD_GEN_SEQ =
            new java.util.concurrent.atomic.AtomicInteger();
    /** 编码器输出帧数：诊断行会从别的线程读（sink=codec 档的统计取它），所以 volatile。 */
    private volatile long encFrames;
    private long encKeyFrames;
    private long encBytes;
    private long encLogAt;
    private long encLogFrames;
    private long encLogBytes;

    /** 平台默认之外的软件回退编码器（AOSP 自带，emulator 上的默认就是它）。 */
    static final String SOFTWARE_AVC = "c2.android.avc.encoder";
    /** 等 CSD 的默认门限：{@code am start} 后正常路径 ~130ms 就吐 CSD，2000ms 有 15 倍余量。 */
    private static final int CSD_WAIT_MS = 2000;
    /** 拉起 App 后没帧时的诊断探针：最多打这么多条（每条间隔 5s，约 1 分钟），有帧就停。 */
    private static final int PROBE_ROUNDS = 12;
    private static final long PROBE_INTERVAL_MS = 5000L;

    RemoteScreen(int winId, int w, int h, int dpi, String pkg, String activity, int userId) {
        this.winId = winId;
        this.w = w;
        this.h = h;
        this.dpi = dpi;
        this.pkg = pkg;
        this.activity = activity;
        this.userId = userId;
    }

    void start() throws Exception {
        // 第一跳：平台默认编码器（真机上是 c2.qti.avc.encoder 这类硬件编码器）。
        // A/B 与回退自测可用 debug.macdesk.remote_enc_first=<编码器名> 指定首跳。
        // 为什么要先存成局部变量：createCodec 现在只在**成功且已发布**后才写 codecName，
        // 建失败时字段里还是旧的（初始是 "-"），日志/回退目标必须用“打算建的那只”。
        final String first = firstEncoderName();
        final String asked = first == null ? "平台默认" : first;
        try {
            createCodec(first);
        } catch (Throwable t) {
            // configure/start 直接被拒（硬件编码器在 shell 身份下不可用是常见形态）。
            // 这时候屏还没建，回退代价最小：直接换软件编码器重来。
            Log.w(TAG, "encoder 建不起来 win=" + winId + " name=" + asked
                    + " err=" + t.getClass().getSimpleName() + " " + RemoteMain.oneLine(t.getMessage()));
            releaseCodec();
            String reason = "encoder_open_" + t.getClass().getSimpleName();
            String sw = softwareEncoderName(first);
            if (sw == null) {
                throw new IllegalStateException("编码器建不起来且无可回退的软件编码器 reason=" + reason);
            }
            Log.i(TAG, "encoder fallback from=" + asked + " to=" + sw + " reason=" + reason
                    + " win=" + winId);
            createCodec(sw);
        }
        // 编码器先 start（createCodec 里）→ 再决定「它的输入面怎么被喂」→ 最后建屏：顺序不能反，见类注释
        createSink(null);
        createScreen();
    }

    /**
     * App 拉起来之后确认编码器真的在出帧（等到首个 CSD）。
     *
     * <p>为什么必须等<b>拉起 App 之后</b>：新建的 VD 上是空屏，SurfaceFlinger 没东西可合成就不产新
     * buffer，surface 输入的编码器也就一帧都收不到。实测（emulator）CSD 总是在 {@code am start}
     * 之后 ~130ms 才来，在 {@code am start} 之前等多久都是 0 —— 所以这个自检必须放在 launch 之后。
     *
     * <p>等不到就受控回退到软件编码器、重建屏、把 App 重新拉起来（见 {@link #fallbackAndRelaunch}）。
     *
     * @return {@code null} = 编码器已经吐 CSD；否则是最后一次失败的原因
     */
    String ensureFrames() {
        if (sink != null && !sink.feedsEncoder()) {
            // 诊断档（imagereader）：帧只被读出来看一眼，根本没进编码器 → 等 CSD 必然超时，
            // 回退重建毫无意义（还会把刚拉起来的内容踢掉）。
            logSink("skip_csd_wait（诊断档：csd_ready=0 是预期）");
            scheduleProbe(PROBE_ROUNDS);
            return null;
        }
        String reason = awaitCsd();
        if (reason != null) {
            // 失败现场先取证：这一行能直接判定“app 有没有被 resume”与“SF 有没有在合成这块屏”
            logNoFrameEvidence(reason);
            // null = 没有可回退的编码器（它自己已经打了 W 日志）：保留现状，不能把屏收掉——
            // 某些实现只是"慢"，后面内容一上来还是会吐 CSD。
            RemoteScreen.Sh r = fallbackAndRelaunch(reason, null);
            if (r != null) {
                if (!r.ok()) Log.w(TAG, "回退后重新拉起 App 失败 win=" + winId + " " + r.describe());
                reason = awaitCsd();
                if (reason != null) {
                    Log.e(TAG, "encoder 回退后仍无 CSD win=" + winId + " encoder=" + codecName
                            + " reason=" + reason
                            + "（宿主会一直 decoded=0；可调 debug.macdesk.remote_csd_wait_ms 加大门限）");
                }
            }
        }
        // gl 档的受控降级：编码器回退都试过之后，如果画面连一帧都没进 GL（frames=0），说明
        // 「VD → SurfaceTexture」这条路在这台机器上也不通；退回 codec 档（= 升级前的现状）不会更差。
        if (reason != null && sink != null && RemoteSink.MODE_GL.equals(sink.mode) && sink.frames() == 0) {
            Log.w(TAG, "remote sink=gl 零帧 → 降级 codec win=" + winId + " reason=" + reason);
            RemoteScreen.Sh r = fallbackAndRelaunch(reason, RemoteSink.MODE_CODEC);
            if (r != null && !r.ok()) Log.w(TAG, "降级 codec 后重新拉起 App 失败 win=" + winId + " " + r.describe());
            reason = awaitCsd();
        }
        // 从这一刻开始才可能有帧：没帧时的诊断探针挂在这里（不管上面成败都要挂）
        scheduleProbe(PROBE_ROUNDS);
        return reason;
    }

    /**
     * 没首帧时把“到底断在哪一环”一次性取证出来，一条日志给出三个答案。
     *
     * <p>为什么必须在失败现场打，而不是只靠 5s 一次的 {@code video probe}：真机上这一行是
     * "屏没合成 / app 没 resume / 编码器没消费"三个假设的**唯一分辨点**，越早拿到越好
     * （早 5s 就直接跳过后面的回退重建实验）。判定表见 R14 文档 §1.2。
     */
    private void logNoFrameEvidence(String reason) {
        String resumed = resumedOnDisplay();
        long sf = screencapBytes();
        String verdict;
        if (resumed == null || "?".equals(resumed)) {
            verdict = "unknown";
        } else if (!"-".equals(resumed)) {
            // 屏上有 RESUMED 的 activity，却还是没帧 → 断点在"合成/编码器消费"，不在 app
            verdict = "app_resumed_but_no_frames";
        } else {
            // 屏上没有任何 RESUMED activity：把 App 拉上去了却没人 resume 它
            verdict = "app_not_resumed";
        }
        Log.w(TAG, "无首帧取证 win=" + winId + " display=" + displayId
                + " reason=" + reason
                + " state=" + stateName(displayState())
                + " resumed=" + resumed + " sf=" + sf
                + " encoder=" + codecName + " verdict=" + verdict);
    }

    /**
     * 回退：换一只软件编码器重建「编码器 + VD」，再把 App 拉回新屏上。
     *
     * <p>顺序硬约束：先 {@code am force-stop} 屏上的 App，再放屏。PUBLIC 屏一 release，它上面的 task
     * 就会被系统迁到主屏（用户最怕的"App 跑到手机上"），所以必须先清 App（与 {@link #release()} ① ② 同序）。
     *
     * @param forcedSinkMode 非 null = 这次重建强制用这一档 sink（gl 零帧时的受控降级）
     * @return 重新 {@code am start} 的结果；{@code null} = 没有可回退的编码器（此时一切未动）
     */
    private Sh fallbackAndRelaunch(String reason, String forcedSinkMode) {
        String sw = softwareEncoderName(codecName);
        if (sw == null) {
            // 没有可换的编码器（例如平台默认本来就是唯一的软件编码器）：回退无意义。
            // 不抛：屏已经建好、App 也拉起来了，某些实现只是"慢"，后面内容一上来还是会吐 CSD。
            Log.w(TAG, "encoder 无回退候选 win=" + winId + " encoder=" + codecName
                    + " reason=" + reason + "（保留当前编码器，等它自己吐 CSD）");
            return null;
        }
        Log.i(TAG, "encoder fallback from=" + codecName + " to=" + sw + " reason=" + reason
                + " timeout_ms=" + csdWaitMs() + " win=" + winId);
        String from = codecName;
        Sh stop = stopApps();
        releaseScreen();
        // 顺序：VD（停生产者）→ sink（gl 档的 EGL window surface 依附在编码器输入面上）→ 编码器
        releaseSink();
        releaseCodec();
        try {
            createCodec(sw);
            createSink(forcedSinkMode);
            createScreen();
        } catch (Throwable t) {
            Log.e(TAG, "encoder 回退重建失败 win=" + winId + " from=" + from + " to=" + sw
                    + " err=" + t.getClass().getSimpleName() + " " + RemoteMain.oneLine(t.getMessage()));
            return null;
        }
        Log.i(TAG, "encoder fallback 重建屏 win=" + winId + " display=" + displayId
                + " encoder=" + codecName + " stop_rc=" + stop.rc);
        return launch();
    }

    /**
     * 等编码器吐出 CSD（{@code INFO_OUTPUT_FORMAT_CHANGED}）。
     *
     * @return {@code null} = 等到了；否则是原因（{@code no_output_format} / {@code codec_error} …）
     */
    private String awaitCsd() {
        long t0 = System.currentTimeMillis();
        long deadline = t0 + csdWaitMs();
        while (System.currentTimeMillis() < deadline) {
            if (csdReady) {
                Log.i(TAG, "encoder csd 就绪 win=" + winId + " encoder=" + codecName
                        + " wait_ms=" + (System.currentTimeMillis() - t0));
                return null;
            }
            if (codecError) return "codec_error";
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "interrupted";
            }
        }
        return csdReady ? null : "no_output_format";
    }

    /**
     * 建这块 VD（输出面 = 编码器的输入面）。
     *
     * <p>顺序硬约束：调用方必须已经 configure + createInputSurface + start() 过编码器（见类注释）。
     */
    private void createScreen() throws Exception {
        // flag 组合**对齐 scrcpy 的 NewDisplayCapture.startNew()**（真机唯一被证明可用的组合）。
        // 关键几枚我们原来漏了：
        //   PRESENTATION(1<<1)             —— 声明这是"呈现用"副屏
        //   ALWAYS_UNLOCKED(1<<12)         —— 永不因锁屏/休眠被置 OFF
        //   DEVICE_DISPLAY_GROUP(1<<15)    —— 并入**设备默认显示组**（只给 OWN_DISPLAY_GROUP 会待在
        //                                     一个独立的显示组里，组的电源策略要单独开）
        //   SHOULD_SHOW_SYSTEM_DECORATIONS(1<<9)
        //                                 —— **scrcpy 的 `--new-display` 默认开这一位**，开了之后副屏上会有
        //                                     系统装饰，并由系统把**启动器**拉起来。这一位是"副屏空屏
        //                                     自我激活"的唯一途径：副屏上没有任何窗口时，系统没有理由把它
        //                                     置 ON，于是它上面的 activity 也不会被提到 RESUMED ——
        //                                     鸡生蛋：没有内容 → 屏不 ON → activity 不 resume → 没有内容。
        //                                     见 R14 文档 §1。可用 debug.macdesk.remote_vd_decor=0 关掉做 A/B。
        final int FLAG_PRESENTATION = 1 << 1;
        final int FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS = 1 << 9;
        final int FLAG_ALWAYS_UNLOCKED = 1 << 12;
        final int FLAG_TOUCH_FEEDBACK_DISABLED = 1 << 13;
        final int FLAG_DEVICE_DISPLAY_GROUP = 1 << 15;
        final boolean decor = propInt("debug.macdesk.remote_vd_decor", 1) != 0;
        int flags = FLAG_TRUSTED
                | FLAG_ROTATES_WITH_CONTENT
                | FLAG_SUPPORTS_TOUCH
                | FLAG_PRESENTATION
                | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                | DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC;
        if (decor) flags |= FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS;
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            flags |= FLAG_OWN_FOCUS | FLAG_OWN_DISPLAY_GROUP
                    | FLAG_ALWAYS_UNLOCKED | FLAG_TOUCH_FEEDBACK_DISABLED | FLAG_DEVICE_DISPLAY_GROUP;
        } else if (android.os.Build.VERSION.SDK_INT >= 33) {
            flags |= FLAG_OWN_DISPLAY_GROUP | FLAG_ALWAYS_UNLOCKED | FLAG_TOUCH_FEEDBACK_DISABLED;
        }
        final Surface out = sink.surface();
        DisplayManager dm = (DisplayManager) RemoteMain.ctx.getSystemService(Context.DISPLAY_SERVICE);
        // VirtualDisplayConfig 是 API 33+ 唯一能带 flags 的入口（带 Surface 的旧重载在 SDK stub 里没有），
        // 它的 Builder 支持 setSurface —— 把编码器输入面直接交给 VD，零拷贝。
        VirtualDisplayConfig.Builder cfgBuilder = new VirtualDisplayConfig.Builder(
                "MacDeskRemote" + winId, w, h, dpi)
                .setFlags(flags)
                .setSurface(out);
        // 「把合成刷新率压到编码器帧率」是我们的自有优化，**两个参考实现都不设这一位**
        // （Qt 版 debug.androdesk.vd_hz 默认 0 = 平台默认；scrcpy 从不设）。
        // 在真机上它是唯一我们与两个"能跑通"的实现都不一致的地方，且 setRequestedRefreshRate
        // 会走厂商的模式选择代码，所以改成默认不设、可用 debug.macdesk.remote_vd_hz=30 打开。
        final int vdHz = propInt("debug.macdesk.remote_vd_hz", 0);
        if (vdHz > 0) cfgBuilder.setRequestedRefreshRate(vdHz);
        VirtualDisplayConfig cfg = cfgBuilder.build();
        vd = dm.createVirtualDisplay(cfg);
        if (vd == null) throw new IllegalStateException("createVirtualDisplay 返回 null");
        Display d = vd.getDisplay();
        displayId = d == null ? -1 : d.getDisplayId();
        // ★ 2026-11-28（Xiaomi 15 Pro / HyperOS 实测，这条是"全程 0 帧"的真正根因）：
        //   这块 VD 建完是 **state OFF** 的 —— app 已经在上面 resume、ctl 全部正常，
        //   但 SurfaceFlinger 不给 OFF 的屏合成 → 任何 sink 都拿不到像素（codec 无 CSD、
        //   imagereader 也 0 帧），于是"换编码器/换 GL 档/等 CSD"全是下游症状。
        //   Mi 5 / 模拟器上新屏默认就是 ON，所以之前只在 15 Pro 上表现为"打不开画面"。
        //   实测给这块屏发一次 WAKEUP(224) 之后 state 变 ON、imagereader 立刻开始出帧
        //   （sink_frames 17 → 34），故建屏后主动唤醒；RESUME/ROTATE/RESIZE 也会再兜一次。
        wakeDisplay("create");
        // 核对 VD 的输出面到底是不是我们给的那块（codec 档 = 编码器输入面；gl = SurfaceTexture 的产出面）。
        // config 里带的 surface 在个别 ROM 上会被丢掉（surface_match=0），那就没有任何消费者在拉这块屏的帧
        // → SF 不合成 → 屏 state OFF、宿主永远黑窗。这里补一次 setSurface 把消费者接回去，成不成功都打日志。
        boolean same = false;
        try {
            Surface got = vd.getSurface();
            same = got != null && got == out;
            if (!same) vd.setSurface(out);
        } catch (Throwable t) {
            Log.w(TAG, "vd setSurface 失败 win=" + winId + " err=" + t.getClass().getSimpleName());
        }
        Log.i(TAG, "建屏 win=" + winId + " display=" + displayId + " " + w + "x" + h + "@" + dpi
                + " flags=0x" + Integer.toHexString(flags)
                + " name=MacDeskRemote" + winId + " surface=" + sink.mode
                + " state=" + stateName(displayState())
                + " decor=" + (decor ? 1 : 0) + " hz=" + (vdHz > 0 ? vdHz : 0)
                + " encoder=" + codecName + " surface_match=" + (same ? 1 : 0));
        logSink("建屏");
        // 这里原来会反射调 IWindowManager.setDisplayImePolicy(displayId, LOCAL)（对齐 Qt 版的"召唤输入法"）。
        // 现在**整段去掉**：远端已不再需要"把输入法画在副屏上"这个功能，而这条反射的作用域在 ROM 之间
        // 不可控 —— 忽略 displayId 的实现会改到默认屏的 IME/手势区域策略，症状正是用户报的
        // "打开远端窗口后手机本机底部手势失效"，且宿主侧完全看不出来。没有需求就没有理由留这个风险。
        Log.i(TAG, "rcmd: ime_policy skip=1 display=" + displayId + " win=" + winId
                + " why=远端无输入法需求且作用域不可控（可能改到默认屏）");
    }

    // ------------------------------------------------------------------ 像素通路（sink）

    /**
     * 建「VD 输出面 → 编码器输入面」这一跳（{@link RemoteSink}）。
     *
     * <p>必须在编码器 {@code createInputSurface()} 之后、建屏之前调用：gl 档要把编码器输入面
     * 包成 EGL 的 window surface 才拿得到给 VD 的那块面。
     *
     * @param forcedMode 非 null = 强制这一档（gl 零帧时降到 codec 用）；null = 读 {@code debug.macdesk.remote_sink}
     */
    private void createSink(String forcedMode) {
        releaseSink();
        sink = RemoteSink.create(this, inputSurface, forcedMode);
    }

    /** 放掉这一跳（gl 档会销毁 EGL 上下文/线程）；编码器输入面不在这里放，归 {@link #releaseCodec()}。 */
    private void releaseSink() {
        RemoteSink s = sink;
        sink = null;
        releaseSinkObj(s);
    }

    /** 放掉**不在字段里**的一跳（resize 换面时旧的那一跳）：调用方保证 VD 已不再引用它。 */
    private void releaseSinkObj(RemoteSink s) {
        if (s == null) return;
        try {
            s.release();
        } catch (Throwable t) {
            Log.w(TAG, "sink 释放失败 win=" + winId + " mode=" + s.mode, t);
        }
    }

    /** 可 grep 的汇总行：档位 / 帧数 / CSD / 编码器 / displayId 全在一起（只认 logcat 时的唯一入口）。 */
    private void logSink(String where) {
        RemoteSink s = sink;
        Log.i(TAG, "remote sink=" + (s == null ? "-" : s.mode)
                + " frames=" + (s == null ? 0 : s.frames())
                + " csd_ready=" + (csdReady ? 1 : 0)
                + " encoder=" + codecName
                + " where=" + where + " win=" + winId + " display=" + displayId);
    }

    /** 当前档位名（宿主/控制面日志用）。 */
    String sinkMode() {
        RemoteSink s = sink;
        return s == null ? "-" : s.mode;
    }

    /** 编码器输出帧数：{@link RemoteSink.CodecSink} 的统计要读它（codec 档的「帧数」就是它）。 */
    /**
     * 一行诊断（ctl {@code DIAG <win>}）：编码器/CSD/输出面/帧数全在里面。
     *
     * <p>为什么必须有它：某些 ROM（15 Pro / HyperOS 实测）上 app_process 的 Log.i **进不了 logcat**，
     * stdout 重定向文件也是 0 字节 —— 出现"ctl 全通、但一帧都没有"时，宿主拿不到任何设备侧线索。
     * 诊断只能走**已经通的那条路**（ctl 一问一答），所以把状态做成可查询的值。
     */
    /** 这块屏**当前**的旋转（0/1/2/3），读 DisplayManager 缓存，不 fork、不 dumpsys。 */
    int currentRotation() {
        try {
            if (vd == null || vd.getDisplay() == null) return 0;
            return vd.getDisplay().getRotation();
        } catch (Throwable t) {
            return 0;
        }
    }

    String diag() {
        RemoteSink sk = sink;
        return "win=" + winId
                + " pkg=" + pkg
                + " vd=" + w + "x" + h + "@" + dpi
                + " display=" + displayId
                + " codec=" + codecName
                + " codec_obj=" + (codec == null ? 0 : 1)
                + " csd_ready=" + (csdReady ? 1 : 0)
                + " csd_len=" + (csdCached == null ? 0 : csdCached.length)
                + " csd_gen=" + csdGeneration
                + " codec_err=" + (codecError ? 1 : 0)
                + " enc_frames=" + encFrames
                + " sink=" + (sk == null ? "-" : sk.mode)
                + " sink_frames=" + (sk == null ? 0 : sk.frames())
                + " sink_first_ms=" + (sk == null ? -1 : sk.firstMs())
                + " sink_feeds=" + (sk == null ? 0 : (sk.feedsEncoder() ? 1 : 0))
                + " input_surface=" + (inputSurface == null ? 0 : 1)
                + " vd_surface=" + (vd == null ? 0 : 1)
                + " suspended=" + (isSuspended() ? 1 : 0);
    }

    long encodedFrames() {
        return encFrames;
    }

    // ------------------------------------------------------------------ 编码器

    /** 1080x1920@30 给 4~6Mbps：约 0.1 bit/px/frame（px*30/10），下限 1.5M 上限 12M。 */
    static int bitrateFor(int w, int h) {
        long px = (long) w * h;
        long bps = px * 30L / 10L;
        return (int) Math.max(1_500_000L, Math.min(12_000_000L, bps));
    }

    /**
     * 动态修改当前编码器码率。
     *
     * @param requestedBps 0 = 回到"按分辨率自动"（{@link #bitrateFor}），否则夹到 1.5–12 Mbps
     * @return 实际采用的 bps（0 = 自动，此时返回自动值）
     */
    synchronized int setBitrate(int requestedBps) throws Exception {
        MediaCodec c = codec;
        if (c == null || released) throw new IllegalStateException("encoder_not_ready");
        boolean auto = requestedBps <= 0;
        int next = auto ? bitrateFor(w, h)
                : Math.max(1_500_000, Math.min(12_000_000, requestedBps));
        android.os.Bundle p = new android.os.Bundle();
        p.putInt("video-bitrate", next);
        c.setParameters(p);
        // 记住用户选择：RESIZE 重建编码器后要按同一档建（否则改尺寸就把画质设置丢了）
        bitrateOverrideBps = auto ? 0 : next;
        Log.i(TAG, "encoder bitrate win=" + winId + " requested=" + requestedBps
                + " actual=" + next + " mode=" + (auto ? "auto" : "live")
                + " resolution=" + w + "x" + h);
        return next;
    }

    /**
     * 建编码器（不建屏）并发布为当前编码器。
     *
     * <p>建屏阶段与回退重建都走这里；{@link #resize} 不走（它要先建好新的、才能放旧的，见
     * {@link #buildEncoder}）。
     *
     * @param encName 编码器名；{@code null} = 平台默认（通常是硬件编码器）
     */
    private void createCodec(String encName) throws Exception {
        adoptEncoder(buildEncoder(encName, w, h));
        startEncoder();
    }

    /**
     * 只建一只编码器：所有中间对象都留在局部变量里，**不碰任何字段、不碰 VD**，失败就地清理。
     *
     * <p>为什么必须这么写：{@link #resize} 的事务是「新编码器先建好 → 换 VD 输出面 → 再放旧的」，
     * 任何一步失败都要能整体回到旧尺寸。如果这里直接写字段，半途失败会让字段指向一只没 start 的编码器，
     * 旧的那只既没被释放也不再被引用 —— 泄漏 + 黑窗，而且日志上看不出来。
     */
    private Enc buildEncoder(String encName, int cw, int ch) throws Exception {
        // 先记“打算建哪只”：建失败时日志里也能看到它（建成后再用 getName() 的真实名字覆盖）
        final String asked = encName == null ? "平台默认" : encName;
        // Baseline（无 B 帧）+ 1s GOP + CBR + low-latency：延迟优先，丢帧后最多 1s 就有 IDR。
        MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC,
                cw & ~1, ch & ~1);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        int bitrate = bitrateOverrideBps > 0 ? bitrateOverrideBps : bitrateFor(cw, ch);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        fmt.setInteger(MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
        trySet(fmt, "profile", MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
        trySet(fmt, "level", MediaCodecInfo.CodecProfileLevel.AVCLevel41);
        trySet(fmt, MediaFormat.KEY_MAX_B_FRAMES, 0);
        // ★ 编码侧帧率硬上限（2026-11-29）：KEY_FRAME_RATE 只是"期望值"，很多硬件编码器不遵守 ——
        //   实测宿主解出来的帧率是 72~116fps（面板只有 60Hz），多出来的帧白烧编码、USB 带宽、宿主解码
        //   与合成，还因为 BufferQueue 满丢掉 39%。`max-fps-to-encoder` 才是真上限（scrcpy 同款，
        //   SurfaceEncoder.java:335；Android 10 之前是私有 key，目标机是 API 36，安全）。
        //   默认 60 = 与面板同频；debug.macdesk.enc_fps_cap 可调（0 = 不设）。
        int fpsCap = propInt("debug.macdesk.enc_fps_cap", 60);
        if (fpsCap > 0) {
            try {
                fmt.setFloat("max-fps-to-encoder", (float) fpsCap);
            } catch (Throwable t) {
                Log.w(TAG, "encoder 参数不支持 key=max-fps-to-encoder cap=" + fpsCap
                        + " err=" + t.getClass().getSimpleName());
            }
        }
        trySet(fmt, "latency", 1);
        trySet(fmt, "low-latency", 1);
        try {
            fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        } catch (Throwable ignore) {
        }
        try {
            fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);   // 0 = realtime
        } catch (Throwable ignore) {
        }

        MediaCodec c = null;
        Surface surface = null;
        HandlerThread thread = null;
        try {
            c = encName == null
                    ? MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    : MediaCodec.createByCodecName(encName);
            c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            surface = c.createInputSurface();
            final String realName = c.getName();
            Log.i(TAG, "encoder win=" + winId + " name=" + realName
                    + " " + (cw & ~1) + "x" + (ch & ~1) + "@30fps"
                    + " bitrate=" + bitrate + " gop_s=1"
                    + " asked=" + asked);

            // setCallback 必须在 start() 之前（Running 态调用会抛 CodecException，实测 2026-11-23）
            thread = new HandlerThread("enc-" + winId);
            thread.start();
            c.setCallback(newCallback(), new Handler(thread.getLooper()));
            return new Enc(c, surface, thread, realName);
        } catch (Throwable t) {
            Log.w(TAG, "encoder 建不起来 win=" + winId + " asked=" + asked
                    + " err=" + t.getClass().getSimpleName() + " " + RemoteMain.oneLine(t.getMessage()));
            // 自己建出来的半成品自己收拾：绝不能动当前正在工作的那只
            releaseQuietly(c, surface, thread);
            if (t instanceof Exception) throw (Exception) t;
            throw new IllegalStateException(t);
        }
    }

    /** 一只已经 configure（可能已 start）的编码器 + 它的输入面与回调线程。 */
    private static final class Enc {
        final MediaCodec codec;
        final Surface surface;
        final HandlerThread thread;
        final String name;

        Enc(MediaCodec codec, Surface surface, HandlerThread thread, String name) {
            this.codec = codec;
            this.surface = surface;
            this.thread = thread;
            this.name = name;
        }
    }

    /** 当前字段里那只编码器的快照（用于「先切字段、再放旧的」，见 {@link #swapTo}）。 */
    private Enc currentEncoder() {
        return new Enc(codec, inputSurface, codecThread, codecName);
    }

    /**
     * 把新编码器发布成当前编码器（不 start）。
     *
     * <p>CSD 相关的三个状态必须一起清零：等 CSD 的循环（OPEN/resize 线程）与
     * {@code mc != codec} 的旧回调过滤都靠它们判断“新的一只到底有没有吐过 CSD”。
     */
    private void adoptEncoder(Enc e) {
        codec = e.codec;
        inputSurface = e.surface;
        codecThread = e.thread;
        codecName = e.name;
        csdReady = false;
        codecError = false;
        csdCached = null;
    }

    /**
     * start 当前编码器 + 要一个同步帧。
     *
     * <p>挂起（CLOSE）状态要补回 5fps：新编码器默认 30fps，换完不补的话「已挂起的窗口」
     * 在 resize 之后会偷偷跑满 30fps。
     */
    private void startEncoder() throws Exception {
        MediaCodec c = codec;
        if (c == null) throw new IllegalStateException("codec_null");
        c.start();
        encLogAt = System.currentTimeMillis();
        if (suspended) setFrameRate(5);
        // start() 之后立刻要一个同步帧：有的实现（含厂商硬件编码器）没收到首个同步帧请求就不开始吐数据，
        // 而 SurfaceFlinger 也只在有消费者时才继续给这块屏合成。哪怕被忽略也无害。
        requestSyncFrame("encoder_start");
    }

    /**
     * 编码器回调。
     *
     * <p>{@code mc != codec} 是**唯一**的旧编码器过滤点：resize/回退重建时字段先切到新的一只，
     * 旧那只 stop() 期间的残留回调在这里被丢掉（否则会去 drain 一只正在 stop 的编码器，
     * 实测报 "Invalid to call during stop()"）。所以<b>任何调用方都必须先切字段、再 stop 旧的</b>。
     */
    private MediaCodec.Callback newCallback() {
        return new MediaCodec.Callback() {
            @Override
            public void onInputBufferAvailable(MediaCodec mc, int index) {
                // surface 输入模式：没有输入缓冲要喂
            }

            @Override
            public void onOutputBufferAvailable(MediaCodec mc, int index, MediaCodec.BufferInfo info) {
                onEncoded(mc, index, info);
            }

            @Override
            public void onError(MediaCodec mc, MediaCodec.CodecException e) {
                if (mc != codec) return;
                codecError = true;
                Log.e(TAG, "encoder error win=" + winId + " name=" + codecName
                        + " err=" + e.getMessage(), e);
            }

            @Override
            public void onOutputFormatChanged(MediaCodec mc, MediaFormat format) {
                // 回退重建时旧编码器的残留回调：它已经在 stop()，CSD 不能算数
                if (mc != codec) return;
                byte[] all = concatCsd(format);
                if (all.length == 0) {
                    Log.w(TAG, "encoder csd 为空 win=" + winId);
                    return;
                }
                // 代数必须**先**递增再置位：resize 的成功日志用“代数变了没”证明 CSD 真的重发了。
                // 取全局序号而不是 ++csdGeneration：STOP → OPEN 换了一块新屏后，同一 winId 的代数
                // 必须仍比旧的（RemoteVideo.CSD_GEN 记的）大，否则写线程的 sent&lt;want 判据失效。
                int gen = CSD_GEN_SEQ.incrementAndGet();
                csdGeneration = gen;
                csdCached = all;
                // 先置位再广播：等 CSD 的循环（OPEN/resize 线程）以它为准，不依赖广播先后
                csdReady = true;
                Log.i(TAG, "encoder csd win=" + winId + " bytes=" + all.length
                        + " name=" + codecName + " gen=" + gen);
                RemoteVideo.onCsd(winId, all, gen);
            }
        };
    }

    /** 释放一只**从不属于字段**的编码器（建失败/建好但没接手）：它从未 start 过，直接 release 即可。 */
    private static void releaseQuietly(MediaCodec c, Surface s, HandlerThread th) {
        try {
            if (c != null) c.release();
        } catch (Throwable ignore) {
        }
        try {
            if (s != null) s.release();
        } catch (Throwable ignore) {
        }
        if (th != null) {
            try {
                th.quitSafely();
            } catch (Throwable ignore) {
            }
        }
    }

    /** csd-0（SPS）+ csd-1（PPS）直接拼成一段 Annex-B：客户端拿它去 configure 解码器。 */
    private static byte[] concatCsd(MediaFormat f) {
        byte[] a = bytesOf(f.getByteBuffer("csd-0"));
        byte[] b = bytesOf(f.getByteBuffer("csd-1"));
        byte[] all = new byte[a.length + b.length];
        System.arraycopy(a, 0, all, 0, a.length);
        System.arraycopy(b, 0, all, a.length, b.length);
        return all;
    }

    private static byte[] bytesOf(ByteBuffer buf) {
        if (buf == null) return new byte[0];
        buf.rewind();
        byte[] out = new byte[buf.remaining()];
        buf.get(out);
        return out;
    }

    private void onEncoded(MediaCodec mc, int index, MediaCodec.BufferInfo info) {
        // 回退/释放时旧编码器的残留回调：codec 已经被摘掉（或已换成新的），这只的缓冲不要了。
        // 不丢的话会去 drain 一只正在 stop() 的编码器（实测报 "Invalid to call during stop()"）。
        if (mc != codec) return;
        try {
            ByteBuffer buf = mc.getOutputBuffer(index);
            if (buf == null || info.size <= 0) return;
            buf.position(info.offset);
            buf.limit(info.offset + info.size);
            byte[] data = new byte[info.size];
            buf.get(data);
            encFrames++;
            encBytes += info.size;
            // 挂起只丢帧，编码器照跑（输入面不能停，见类注释）
            if (!suspended) {
                boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                if (key) encKeyFrames++;
                // pts 用「发送时刻」的 nanoTime/1000：编码器给的 presentationTimeUs 时基不可信，
                // 宿主只需要「设备发 → 宿主收」这一段（传输延迟）
                RemoteVideo.onFrame(winId, System.nanoTime() / 1000, data, key);
                if (key) Log.i(TAG, "encoder idr win=" + winId + " bytes=" + info.size);
            }
            long now = System.currentTimeMillis();
            if (now - encLogAt >= 5000) {
                long df = encFrames - encLogFrames;
                long db = encBytes - encLogBytes;
                long dt = now - encLogAt;
                encLogAt = now;
                encLogFrames = encFrames;
                encLogBytes = encBytes;
                Log.i(TAG, "encoder stats win=" + winId + " frames=" + encFrames
                        + " fps≈" + (df * 1000 / Math.max(1, dt))
                        + " kbps≈" + (db * 8 / Math.max(1, dt)));
            }
        } catch (IllegalStateException e) {
            // 释放/回退与回调赛跑：编码器已经在 stop()，这一帧没有意义（不是故障，不打堆栈）
            Log.i(TAG, "drain 忽略 win=" + winId + " reason=" + e.getMessage());
        } catch (Throwable t) {
            Log.w(TAG, "drain 异常 win=" + winId, t);
        } finally {
            if (mc == codec) {
                try {
                    mc.releaseOutputBuffer(index, false);
                } catch (Throwable ignore) {
                }
            }
        }
    }

    /** 主动要一个 IDR：首帧、新视频连接、丢帧恢复都靠它（Qt 版同样手段）。 */
    void requestKeyFrame() {
        requestSyncFrame("按需");
    }

    private void requestSyncFrame(String reason) {
        try {
            MediaCodec c = codec;
            if (c == null) return;
            android.os.Bundle p = new android.os.Bundle();
            p.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            c.setParameters(p);
            Log.i(TAG, "请求同步帧 win=" + winId + " reason=" + reason);
        } catch (Throwable t) {
            Log.w(TAG, "请求同步帧失败 win=" + winId + " reason=" + reason
                    + " err=" + t.getClass().getSimpleName());
        }
    }

    /** 最近缓存的 CSD（没有就 null）：新视频连接靠它补发。 */
    byte[] csd() {
        return csdCached;
    }

    /** CSD 代数（每次编码器重建 +1）：控制面日志 / 新连接补发用它区分“哪一份 CSD”。 */
    int csdGeneration() {
        return csdGeneration;
    }

    private void releaseCodec() {
        // 先摘引用再 stop：从此这只编码器的回调都在 onEncoded 第一行被丢掉，
        // 否则 stop() 与回调赛跑会抛 "Invalid to call during stop()"
        Enc e = currentEncoder();
        codec = null;
        inputSurface = null;
        codecThread = null;
        releaseEncoder(e);
    }

    /**
     * 释放一只**已经不在字段里**的编码器。
     *
     * <p>必须由调用方先切字段：{@code mc != codec} 是回调过滤的唯一依据，
     * 反过来（先 stop 再切）就会出现“drain 一只正在 stop 的编码器”。
     */
    private void releaseEncoder(Enc e) {
        if (e == null) return;
        try {
            if (e.codec != null) e.codec.stop();
        } catch (Throwable ignore) {
        }
        try {
            if (e.codec != null) e.codec.release();
        } catch (Throwable ignore) {
        }
        try {
            if (e.surface != null) e.surface.release();
        } catch (Throwable ignore) {
        }
        if (e.thread != null) {
            try {
                e.thread.quitSafely();
            } catch (Throwable ignore) {
            }
        }
    }

    /**
     * 只放掉 VD（不动编码器）：回退重建时要用，因为新编码器的输入面必须换成 VD 的新输出面。
     *
     * <p>不管屏上的 App：调用方负责先把它清掉（{@link #fallbackAndRelaunch} 在调本方法前
     * 先 {@code am force-stop}）。{@code start()} 阶段屏还没交给宿主、App 也还没拉起来，不存在迁移问题。
     */
    private void releaseScreen() {
        try {
            if (vd != null) vd.release();
        } catch (Throwable t) {
            Log.w(TAG, "回退释放旧屏失败 win=" + winId, t);
        }
        vd = null;
        displayId = -1;
    }

    // ------------------------------------------------------------------ 诊断与编码器选择

    /** 当前这块 VD 的电源状态（{@link Display#getState()}）；拿不到就 -1。 */
    private int displayState() {
        try {
            Display d = vd == null ? null : vd.getDisplay();
            return d == null ? -1 : d.getState();
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 把 {@link Display#getState()} 转成可 grep 的短名：真机上"屏 ON/OFF"就是看这个。 */
    private static String stateName(int state) {
        switch (state) {
            case Display.STATE_OFF:
                return "OFF";
            case Display.STATE_ON:
                return "ON";
            case Display.STATE_DOZE:
                return "DOZE";
            case Display.STATE_DOZE_SUSPEND:
                return "DOZE_SUSPEND";
            case Display.STATE_ON_SUSPEND:
                return "ON_SUSPEND";
            case Display.STATE_VR:
                return "VR";
            default:
                return "UNKNOWN";
        }
    }

    /**
     * 建屏后的诊断探针：没吃到帧就每 5s 一条，最多 {@link #PROBE_ROUNDS} 条，有帧就不再打了。
     *
     * <p>为什么必须要有：断在"编码器不吐 CSD"时，{@code encoder stats}（在 onEncoded 里）永远不会打印，
     * 日志上只剩建屏那一条 —— 真机上没法分清是"屏没合成"还是"编码器没动"。这行把三件事放在一起：
     * VD 的实际 state、编码器名、CSD 到没到。真机验证只需要 grep {@code video probe}。
     *
     * <p>投在编码器线程上：与 onEncoded 串行，读计数没有竞争。
     */
    private void scheduleProbe(final int rounds) {
        final HandlerThread ht = codecThread;
        if (ht == null || rounds <= 0) return;
        new Handler(ht.getLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                if (released) return;
                boolean live = encFrames > 0;
                RemoteSink s = sink;
                // 两个关键取证量（真机上“屏 OFF / app 被 pause / SF 没合成”三者分不开，就靠它们）：
                //   resumed= 这块屏的 top-resumed activity（`-` = 屏上没有任何 activity 处于 RESUMED；
                //            `?` = dumpsys 没跑成功）——**权威判据**
                //   sf=      对这块屏 `screencap | wc -c` 的字节数（~82B = SF 没东西可合成；
                //            -1 = 这台机器的 screencap 不支持虚拟屏）——旁证
                // 这两条 shell 只在还没出帧时跑（出帧后不必花这个钱）。
                String resumed = "-";
                long sfBytes = -1;
                if (!live) {
                    resumed = resumedOnDisplay();
                    sfBytes = screencapBytes();
                }
                Log.i(TAG, "video probe win=" + winId + " display=" + displayId
                        + " state=" + stateName(displayState())
                        + " encoder=" + codecName
                        + " sink=" + (s == null ? "-" : s.mode)
                        + " sink_frames=" + (s == null ? 0 : s.frames())
                        + " csd_ready=" + (csdReady ? 1 : 0)
                        + " frames=" + encFrames + " idr=" + encKeyFrames
                        + " resumed=" + resumed + " sf=" + sfBytes
                        + " round=" + (PROBE_ROUNDS - rounds + 1));
                logSink("probe round=" + (PROBE_ROUNDS - rounds + 1));
                if (!live) scheduleProbe(rounds - 1);
            }
        }, PROBE_INTERVAL_MS);
    }

    /**
     * 这块屏当前的 top-resumed activity（`pkg/act` 短名）；没有就 `-`。
     *
     * <p>为什么要它：`dumpsys activity` 里一个 task 挂着 `mLastPausedActivity` 只能说明“它被 pause 过”，
     * 分不出“从来没 resume”和“resume 之后被压下去”；{@code topResumedActivity=} 才是权威判据。
     * 只 grep 几行头，输出很小；失败也不影响主流程。
     *
     * <p><b>为什么要容错三种写法</b>：不同 ROM/HyperOS 的 dumpsys 把“谁在 RESUMED”印在不同的字段上 ——
     * {@code topResumedActivity=}（AOSP 14+）、{@code mResumedActivity=}（旧）、或者只有
     * {@code state=RESUMED}。少认一种就会把“其实 resume 了”误判成 `-`，而这一行正是真机上唯一的判据。
     */
    private String resumedOnDisplay() {
        if (displayId < 0) return "-";
        Sh d = shQuiet("dumpsys activity activities"
                + " | grep -E '^ *Display #|^ *topResumedActivity=|^ *mResumedActivity=|^ *state=RESUMED'");
        if (!d.ok()) {
            // 只在这里失败一次就记一条：真机上 grep 本身不该失败，失败一定是 shell/权限/超时
            Log.w(TAG, "resumed 查询失败 win=" + winId + " rc=" + d.rc
                    + " cost_ms=" + d.costMs + " out=" + RemoteMain.oneLine(d.out));
            return "?";
        }
        final int from = "Display #".length();
        int cur = -1;
        String top = null;
        boolean anyResumed = false;
        for (String line : d.out.split("\n")) {
            String t = line.trim();
            if (t.startsWith("Display #")) {
                // 上一个 display 段结束：如果它就是目标屏，就地给结果
                if (cur == displayId) return top != null ? top : (anyResumed ? "resumed*" : "-");
                // "Display #218 (activities from top to bottom):" → 数字在 '#' 之后、下一个空格之前
                int sp = t.indexOf(' ', from);
                try {
                    cur = Integer.parseInt(t.substring(from, sp < 0 ? t.length() : sp).trim());
                } catch (Throwable ignore) {
                    cur = -1;
                }
                continue;
            }
            if (cur != displayId) continue;
            int eq = t.indexOf("topResumedActivity=");
            if (eq < 0) eq = t.indexOf("mResumedActivity=");
            if (eq >= 0) {
                if (top == null) top = component(t, eq);
                continue;
            }
            if (t.contains("state=RESUMED")) anyResumed = true;
        }
        if (cur != displayId) return "-";
        return top != null ? top : (anyResumed ? "resumed*" : "-");
    }

    /** 从 `topResumedActivity=ActivityRecord{13989827 u0 com.x/.Y t94}` 里取 `com.x/.Y`。 */
    private static String component(String line, int eq) {
        String v = line.substring(eq);
        v = v.substring(v.indexOf('=') + 1);
        String[] parts = v.split(" ");
        // ActivityRecord{<hash> u<user> <component> t<task>} → 倒数第二段就是组件名
        return parts.length >= 3 ? parts[parts.length - 2] : v;
    }

    /**
     * 对这块屏 {@code screencap | wc -c}：>1KB = SurfaceFlinger 真的在合成它；~82B = 空帧。
     *
     * <p><b>不可靠，只作旁证</b>：emulator(API 36) 上 {@code screencap -d <vd>} 直接报
     * {@code Display Id '<id>' is not valid}（返回 -1）；真机上可用（R10 实测 82B = 空帧）。
     * 所以判定不依赖它，权威判据是 {@link #resumedOnDisplay()}。
     */
    private long screencapBytes() {
        if (displayId < 0) return -1;
        Sh d = shQuiet("screencap -d " + displayId + " | wc -c");
        try {
            return Long.parseLong(d.out.trim());
        } catch (Throwable ignore) {
            return -1;
        }
    }

    /** 首跳编码器名：{@code debug.macdesk.remote_enc_first} 可指定（A/B 与回退自测），空 = 平台默认。 */
    private static String firstEncoderName() {
        String v = prop("debug.macdesk.remote_enc_first", "");
        return v.isEmpty() ? null : v;
    }

    /** 等 CSD 的门限：{@code debug.macdesk.remote_csd_wait_ms} 可调（慢设备加大），默认 {@link #CSD_WAIT_MS}。 */
    private static int csdWaitMs() {
        int v = propInt("debug.macdesk.remote_csd_wait_ms", CSD_WAIT_MS);
        return Math.max(0, Math.min(30000, v));
    }

    /**
     * 找一个可回退的软件 AVC 编码器：优先 {@link #SOFTWARE_AVC}，其次任意"非硬件加速 + 支持 surface 输入"
     * 的 AVC 编码器；只有当前这一只可用时返回 {@code null}（回退没有意义）。
     */
    private static String softwareEncoderName(String current) {
        MediaCodecInfo pick = null;
        try {
            for (MediaCodecInfo ci : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                try {
                    if (!ci.isEncoder()) continue;
                    // isHardwareAccelerated() 是 API 29+：老系统上调用会抛，按"不确定=不当回退目标"处理
                    if (android.os.Build.VERSION.SDK_INT >= 29 && ci.isHardwareAccelerated()) continue;
                } catch (Throwable ignore) {
                    continue;
                }
                if (!supportsAvcSurface(ci)) continue;
                String n = ci.getName();
                if (n == null || n.equals(current)) continue;
                if (SOFTWARE_AVC.equals(n)) return SOFTWARE_AVC;
                if (pick == null) pick = ci;
            }
        } catch (Throwable t) {
            Log.w(TAG, "枚举编码器失败 err=" + t.getClass().getSimpleName());
            return null;
        }
        return pick == null ? null : pick.getName();
    }

    /** 这只编码器能不能吃 surface 输入（COLOR_FormatSurface = 编码器输入面的前置条件）。 */
    private static boolean supportsAvcSurface(MediaCodecInfo ci) {
        try {
            for (String type : ci.getSupportedTypes()) {
                if (!MediaFormat.MIMETYPE_VIDEO_AVC.equalsIgnoreCase(type)) continue;
                MediaCodecInfo.CodecCapabilities cap = ci.getCapabilitiesForType(type);
                for (int f : cap.colorFormats) {
                    if (f == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) return true;
                }
            }
        } catch (Throwable ignore) {
            // 某个类型的能力读不到就当不支持
        }
        return false;
    }

    /** 读系统属性（调试开关统一走这里，同 GuestUserService）。sink 档位开关也要用，故包内可见。 */
    static String prop(String key, String def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getDeclaredMethod("get", String.class, String.class);
            get.setAccessible(true);
            String v = (String) get.invoke(null, key, def);
            return v == null ? def : v.trim();
        } catch (Throwable t) {
            return def;
        }
    }

    /** 读系统属性（调试开关统一走这里）。包内其它类（sink / video）的开关也走它，故包内可见。 */
    static int propInt(String key, int def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getDeclaredMethod("getInt", String.class, int.class);
            get.setAccessible(true);
            return (Integer) get.invoke(null, key, def);
        } catch (Throwable t) {
            return def;
        }
    }

    private static void trySet(MediaFormat f, String key, int value) {
        try {
            f.setInteger(key, value);
        } catch (Throwable ignore) {
        }
    }

    /**
     * 只把 App 拉到这块屏的前台（屏不重建）。断连重连后复用屏走这里。
     */
    Sh launch() {
        // 真机（Xiaomi 15 Pro / Android 16）实测：App 已经在前台时，`am start --display <vd>`
        // 会回 "Warning: Activity not started, intent has been delivered to currently running
        // top-most instance." —— 窗口**没有被搬到我们的虚拟屏上**，于是这块屏上没有任何 layer，
        // SurfaceFlinger 不合成它（display state 变 OFF），编码器一帧都收不到。
        // 判据：先看目标 display 上有没有这个包的 ActivityRecord；没有就先 force-stop 再拉。
        boolean onVd = activityOnDisplay();
        if (!onVd) {
            Sh kill = sh("am force-stop " + pkg);
            Log.i(TAG, "launch 先 force-stop win=" + winId + " pkg=" + pkg + " rc=" + kill.rc);
        }
        // `-f` 里的 intent flags：**默认 0x10000000 = FLAG_ACTIVITY_NEW_TASK，即 scrcpy 的取值**
        // （scrcpy Device.startApp()：launchIntent.addFlags(FLAG_ACTIVITY_NEW_TASK) + ActivityOptions.setLaunchDisplayId；
        //  Qt 版 launch()：`am start -W --display <id> --user <u> -n comp`，不带任何 -f）。
        // 以前我们硬编码 0x18000000（加了 FLAG_ACTIVITY_MULTIPLE_TASK），两个能跑通的实现都没有这一位，
        // 而且它会让同一个 App 在副屏上反复新建 task。改成可调：真机上可直接
        //   setprop debug.macdesk.remote_launch_flags 0x18000000   （回到老行为）
        //   setprop debug.macdesk.remote_launch_flags 0            （完全不带 -f，同 Qt 版）
        // 不用重新编译就能 A/B —— 这是这条链路上唯一改一行就能排除的变量。
        final String f = prop("debug.macdesk.remote_launch_flags", "0x10000000");
        final String flagsArg = f.isEmpty() || "0".equals(f) ? "" : (" -f " + f);
        // 关于「打开 USB 上的 App 时手机会先闪一下」：实测这台手机的 `am start` **不支持**
        // `--no-window-animation`（加上去直接 rc=255，App 拉不起来），所以不能从命令行关动画。
        // 日志证据指向 MIUI 的过场动画/副屏桌面：
        //   12:21:18.393 com.miui.home/.launcher.SecondaryDisplayLauncher（给 VD 起副屏桌面）
        //   12:21:18.645 START u0 {flg=0x10000000} replacingTask != null notifyTaskRemoved Task{…}
        // 要验证是不是动画，可以把手机全局动画档位设为 0（会同时影响手机其它动画，验完要改回）：
        //   settings put global window_animation_scale 0 / transition_animation_scale 0
        //   settings put global animator_duration_scale 0
        Sh r = sh("am start -W --display " + displayId + flagsArg + " --user " + userId
                + " -n " + pkg + "/" + activity);
        Log.i(TAG, "launch win=" + winId + " display=" + displayId + " pkg=" + pkg
                + " onVd_before=" + (onVd ? 1 : 0) + " f=" + (flagsArg.isEmpty() ? "-" : f)
                + " rc=" + r.rc);
        // 开窗成功之后把输入焦点要回默认屏一次（见 focusDefaultDisplay 的注释：这是"手机本机手势还能用"的
        // 补偿动作，OWN_FOCUS 这块屏没法去掉 —— 去掉之后注入的点击会跨屏搬迁焦点）。
        if (r.ok()) focusDefaultDisplay("open");
        return r;
    }

    /**
     * 把<b>默认屏</b>的输入焦点要回来一次（建屏/拉起 App 之后调，不是热路径）。
     *
     * <p>为什么需要：这块 VD 开了 {@code FLAG_OWN_FOCUS}（注入必需：否则点一下就把焦点搬到别的屏，
     * 实测命中率 4/8 → 8/8），而 OWN_FOCUS 屏会自己持有一份 focused root task；部分 ROM 在新屏持有
     * 焦点之后，默认屏的 focused task 不再被重新断言，SystemUI 的全面屏手势区（底部手势条）就跟着失效 ——
     * 用户的体感正是"打开远端 App 之后就回不去了，关窗也不恢复"。
     *
     * <p>为什么用 {@code am task focus <默认屏 top task>}：它只把 ATM 的 focused task 重新指回默认屏
     * 自己最上面那个 task（本来就在前台，等于一次无害的重复断言），不启动/不切换任何 Activity；
     * 比 {@code input -d 0 keyevent KEYCODE_WAKEUP} 更精准（后者在屏 OFF 时会把手机点亮）。
     *
     * <p>失败/拿不到 task 都只打日志：这是补偿动作，不能让开窗失败。
     * {@code debug.macdesk.remote_focus_return=0} 可整体关掉做 A/B。
     */
    /**
     * 手势结束之后把默认屏的输入焦点要回来（节流 + 异步）。
     *
     * <p>为什么需要「每次都拉」而不只是开窗拉一次：这块 VD 开了 OWN_FOCUS，**每注入一次输入**，
     * ATM 的 focusedTask 就会再回到虚拟屏；只在 open 时拉一次的话，用户点两下手机手势就又没反应了。
     *
     * <p>为什么不用定时轮询 {@code dumpsys}：这台手机上 dumpsys 很贵（之前 2s 轮询 dumpsys 把 USB
     * 链路跑断过），而“焦点被拿走”只会发生在注入之后 —— 按事件触发既准又便宜。
     *
     * <p>为什么另起线程：{@link #focusDefaultDisplay} 要跑 dumpsys + {@code am task focus}（两条 shell
     * 往返，几百毫秒），放在 ctl 线程上会让下一次手势的注入排队等它。
     */
    void nudgeDefaultFocus() {
        if (displayId < 0 || displayId == Display.DEFAULT_DISPLAY) return;
        if (propInt("debug.macdesk.remote_focus_return", 1) == 0) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastFocusNudgeAt < FOCUS_RETURN_MIN_MS) return;
        lastFocusNudgeAt = now;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                focusDefaultDisplay("after_input");
            }
        }, "focus-return-" + winId);
        t.setDaemon(true);
        t.start();
    }

    private void focusDefaultDisplay(String why) {
        if (displayId < 0 || displayId == Display.DEFAULT_DISPLAY) return;
        if (propInt("debug.macdesk.remote_focus_return", 1) == 0) return;
        // 必须按 display 段取：dumpsys 里 display 段的顺序不固定（实测 VD 段可能排在 #0 前面），
        // 直接取第一条 topResumedActivity 会拿到虚拟屏自己的 task。
        Sh d = shQuiet("dumpsys activity activities | sed -n '/Display #0 /,/Display #/p'"
                + " | grep -m4 -E 'Task\\{|topResumedActivity='");
        int taskId = topTaskOf(d.out);
        if (taskId < 0) {
            Log.i(TAG, "rcmd: focus_default_display why=" + why + " display=0 task=-"
                    + " skip=1 reason=默认屏没有可聚焦的 task rc=" + d.rc);
            return;
        }
        Sh f = sh("am task focus " + taskId);
        Log.i(TAG, "rcmd: focus_default_display why=" + why + " display=0 task=" + taskId
                + " rc=" + f.rc + " out=" + RemoteMain.oneLine(f.out));
    }

    /** 从 {@code Display #0} 段落里取最上面那个 task 的 id（`* Task{889fb69 #204 …}` → 204）；没有就 -1。 */
    private static int topTaskOf(String dump) {
        if (dump == null) return -1;
        for (String line : dump.split("\n")) {
            int at = line.indexOf("Task{");
            if (at < 0) continue;
            int hash = line.indexOf('#', at);
            if (hash < 0 || hash + 1 >= line.length()) continue;
            int k = hash + 1;
            while (k < line.length() && Character.isDigit(line.charAt(k))) k++;
            if (k == hash + 1) continue;
            try {
                return Integer.parseInt(line.substring(hash + 1, k));
            } catch (Throwable ignore) {
                return -1;
            }
        }
        return -1;
    }

    /**
     * 目标 App 是否已经在我们这块虚拟屏上（有 ActivityRecord）。
     *
     * <p>只看 display 段落里的 "pkg/" 字样：`dumpsys activity activities` 会把每个 display
     * 的 task/activity 列在 "Display #<id>" 下面，跨 display 不会混。
     */
    private boolean activityOnDisplay() {
        if (displayId < 0) return false;
        Sh d = sh("dumpsys activity activities | sed -n \"/Display #" + displayId + "/,/Display #/p\""
                + " | grep -c \"" + pkg + "/\"");
        try {
            return Integer.parseInt(d.out.trim()) > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 把 {@code -} 这种"没给启动 Activity"的包名解析成真正的入口类。
     *
     * <p>为什么在服务端解：宿主机上没有目标设备的包清单，主机不可能自己算出 {@code pkg/activity}；
     * 而 {@code PackageManager.getLaunchIntentForPackage} 在 shell 身份下完全可用。
     *
     * @return 类名（带前导点的短形式，与 am start 的习惯写法一致）；解析不到返回 null
     */
    static String resolveActivity(String pkg) {
        if (pkg == null || pkg.isEmpty()) return null;
        try {
            android.content.Intent it = RemoteMain.ctx.getPackageManager().getLaunchIntentForPackage(pkg);
            if (it == null || it.getComponent() == null) return null;
            String cls = it.getComponent().getClassName();
            if (cls == null) return null;
            return cls.startsWith(pkg + ".") ? cls.substring(pkg.length()) : cls;
        } catch (Throwable t) {
            Log.w(TAG, "解析启动 Activity 失败 pkg=" + pkg + " err=" + t.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 真·重启 App：只发 {@code am start} 是 no-op（App 已在前台时系统只回 "delivered to
     * currently running top-most instance"），必须先 force-stop 再拉起来。
     */
    Sh restart() {
        Sh stop = sh("am force-stop --user " + userId + " " + pkg);
        try {
            // 进程被杀到新进程起界面之间有空档，稍等一下更稳（Qt 版同款 150ms）
            Thread.sleep(150L);
        } catch (InterruptedException ignore) {
            Thread.currentThread().interrupt();
        }
        Sh start = launch();
        Log.i(TAG, "restart win=" + winId + " pkg=" + pkg + " stop_rc=" + stop.rc
                + " start_rc=" + start.rc + " (force-stop + am start)");
        return start;
    }

    /**
     * 把这块 VD 唤醒（发 KEYCODE_WAKEUP(224) 到该显示）。
     *
     * <p>为什么用 {@code input -d <id> keyevent}：我们本来就是 shell 身份，这条命令等价于
     * "对这个显示器按一下电源键"，能把 {@code DisplayInfo.state} 从 OFF 翻到 ON；
     * 反射去调 DisplayControl 需要 display token（虚拟屏拿不到），而且权限路径更长。
     * 只在建屏/恢复/改尺寸后调用，不是热路径。
     *
     * <p><b>为什么要回查 state</b>：{@code input} 对不存在的 displayId 也回 rc=0（emulator API 36 实测
     * {@code input -d 9999 keyevent 224} → rc=0），所以"命令成功"证明不了 {@code -d} 真的生效。
     * 而 {@code -d} 被忽略的 ROM 上，这一下就是给**默认屏**按电源键（手机自己亮屏/锁屏状态被改）——
     * 那正是"打开远端窗口后手机本机行为异常"这条事故链上の一环。判据只能是自己这块屏的 state：
     * 唤醒后仍然是 OFF 就打 W，让宿主/真机上 grep 一眼就能对上。
     */
    void wakeDisplay(String why) {
        if (displayId < 0) return;
        final int before = displayState();
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c",
                    "input -d " + displayId + " keyevent 224 2>&1"});
            int rc = p.waitFor();
            final int after = displayState();
            Log.i(TAG, "rcmd: wake display=" + displayId + " why=" + why + " rc=" + rc
                    + " before=" + stateName(before) + " after=" + stateName(after));
            if (after != Display.STATE_ON) {
                Log.w(TAG, "rcmd: wake 未生效 display=" + displayId + " why=" + why
                        + " after=" + stateName(after) + " rc=" + rc
                        + " → -d 可能被忽略（这条 keyevent 有可能打到默认屏）");
            }
        } catch (Throwable t) {
            Log.w(TAG, "rcmd: wake 失败 display=" + displayId + " why=" + why
                    + " err=" + t.getClass().getSimpleName());
        }
    }

    void setSuspended(boolean on) {
        suspended = on;
        // 恢复时兜一次唤醒：某些 ROM（15 Pro）挂起期间会把这块屏置 OFF 且不会自己回来
        if (!on) wakeDisplay("resume");
        // 挂起就把编码帧率降到 5fps：编码器不停（输入面不能停），但没必要 30fps 烧 CPU/带宽
        setFrameRate(on ? 5 : 30);
        Log.i(TAG, "suspend win=" + winId + " on=" + (on ? 1 : 0) + " display=" + displayId);
    }

    /** 改编码帧率（setParameters）：resize 重建编码器后要把“挂起”的 5fps 补回去（见 startEncoder）。 */
    private void setFrameRate(int fps) {
        try {
            MediaCodec c = codec;
            if (c != null) {
                android.os.Bundle p = new android.os.Bundle();
                p.putInt(MediaFormat.KEY_FRAME_RATE, fps);
                c.setParameters(p);
            }
        } catch (Throwable t) {
            Log.w(TAG, "suspend 改帧率失败 win=" + winId + " fps=" + fps
                    + " err=" + t.getClass().getSimpleName());
        }
    }

    boolean isSuspended() {
        return suspended;
    }

    /**
     * 只改密度：像素数没变 → 编码器不用重建（{@link #resize} 的 dpi-only 分支同理）。
     *
     * <p>与 {@link #resize} 用同一把锁：DPI 与 RESIZE 可能来自两条 ctl 连接，
     * 同时改 {@code vd} 会让“旧尺寸/新密度”这种中间态落进字段（而字段是 matches()/LIST 的依据）。
     */
    synchronized void setDpi(int newDpi) {
        int v = clampDpi(newDpi);
        vd.resize(w, h, v);
        dpi = v;
        Log.i(TAG, "dpi win=" + winId + " -> " + v + " display=" + displayId);
    }

    private static int clampDpi(int dpi) {
        return Math.max(72, Math.min(640, dpi));
    }

    /**
     * 给这块虚拟屏<b>强制方向</b>（-1=跟随 App，0=竖屏，1=横屏），命令串与宿主
     * {@code DesktopView.setGuestRotation} 逐字一致：
     * <pre>
     *   cmd window fixed-to-user-rotation -d &lt;id&gt; enabled   # 忽略 App 自己的 orientation 请求
     *   cmd window user-rotation -d &lt;id&gt; lock 1              # 锁横屏（0=竖屏）
     *   cmd window fixed-to-user-rotation -d &lt;id&gt; default   # -1：把方向控制交还回去
     *   cmd window user-rotation -d &lt;id&gt; free
     * </pre>
     *
     * <p><b>为什么必须与宿主同一套参数</b>：这三档在宿主那边是 {@code ShizukuBridge} 身份跑的，到了远端
     * 换成本服务的 shell(uid 2000) 身份 —— 身份不同、命令串若也不同，宿主侧既有的 {@code pollRotation}
     * （读 {@code dumpsys display} 的 rotation）就会对不上，症状是“面板点了 OK、屏却没转”。
     *
     * <p><b>为什么 -1 用 {@code default} + {@code free}</b>：{@code fixed-to-user-rotation} 只决定“是否忽略
     * App 的方向请求”，方向本身锁在 {@code user-rotation} 里。之前锁过 1 而这里只发 {@code enabled}，
     * 方向仍然是 1 —— 用户点“跟随 App”却还是横的。{@code free} 才是解方向锁的那一半（宿主同一处也是这两条）。
     *
     * <p><b>为什么要前后各查一次默认屏</b>（{@code cmd window user-rotation -d 0} 与
     * {@code fixed-to-user-rotation -d 0} 不带参数时就是打印当前值，emulator API 36 实测）：
     * 这条链上最危险的不是失败，而是<b>假成功</b>—— 某些 ROM 的 {@code cmd window} 忽略 {@code -d}，
     * 两条命令都回 rc=0 却作用在**默认屏**上，把用户手机的方向锁死 → 底部全面屏手势条几何错乱
     * （用户报的“打开远端 App 后手机本机手势失效”）。所以命令前后各取一份默认屏状态，
     * 变了就立刻按原值写回去，并回 {@code ok=0 reason=display_scale_leak} 让宿主知道这块屏没转成。
     *
     * <p><b>为什么不再降级 {@code settings put system}</b>：settings 没有 per-display 维度，它摆的是
     * **整机**的方向 —— 对这块 VD 一点用都没有（VD 只跟 App 请求的内容方向），却会把手机自己的方向
     * 锁死、且关窗也不会自己恢复。那是纯副作用 + 假成功，比直接回 ERR 差得多。所以这条路已删掉，
     * 走不到 cmd 就如实回 {@code reason=cmd_rejected}（{@code via=settings} 从此不会出现）。
     *
     * <p>故意<b>不取</b> {@code synchronized (this)}：方向与像素事务没有共享字段，而每条 {@code cmd window}
     * 都是一个 shell 子进程（几十毫秒到秒级），持锁会把 CLOSE/DPI/下一笔 resize 一起押在这里。
     *
     * @return {@code ok=0} 时 {@code reason} 是可 grep 的短原因（不含空格，可直接进 {@code reason=}）
     */
    Rot rotate(int mode) {
        final int id = displayId;
        final String head = "svc: rotate win=" + winId + " display=" + id + " mode=" + mode;
        if (released || id < 0) {
            Log.w(TAG, head + " ok=0 via=none reason=no_screen released=" + (released ? 1 : 0));
            return new Rot(false, "none", "no_screen");
        }
        // 只认宿主的三档：其它值按“最接近的一档”处理（宿主不会发，手工 nc 调试时才会）
        final int m = mode < 0 ? -1 : (mode == 0 ? 0 : 1);
        // 前校验：默认屏的当前方向控制态（自己就是默认屏时不查，也没得查）
        final String defBefore = id == Display.DEFAULT_DISPLAY ? null : rotationStateOf(Display.DEFAULT_DISPLAY);
        Sh a = sh(m < 0
                ? "cmd window fixed-to-user-rotation -d " + id + " default"
                : "cmd window fixed-to-user-rotation -d " + id + " enabled");
        Sh b = sh(m < 0
                ? "cmd window user-rotation -d " + id + " free"
                : "cmd window user-rotation -d " + id + " lock " + m);
        final String defAfter = id == Display.DEFAULT_DISPLAY ? null : rotationStateOf(Display.DEFAULT_DISPLAY);
        if (!sameRotationState(defBefore, defAfter)) {
            // 作用域漏了：立刻按原值复位（不是盲发 free/default —— 用户可能本来就锁了某个方向）
            boolean back = restoreRotationState(Display.DEFAULT_DISPLAY, defBefore);
            Log.e(TAG, "rcmd: restore_default_display_rotation why=rotate_scope_leak display=0"
                    + " win=" + winId + " before=" + defBefore + " after=" + defAfter
                    + " restored=" + (back ? 1 : 0));
            Log.w(TAG, head + " ok=0 via=cmd reason=display_scope_leak"
                    + " fixed_rc=" + a.rc + " lock_rc=" + b.rc);
            return new Rot(false, "cmd", "display_scope_leak");
        }
        if (a.ok() && b.ok()) {
            Log.i(TAG, head + " ok=1 via=cmd def_check="
                    + (defBefore == null ? 0 : 1) + " def_state=" + (defBefore == null ? "-" : defBefore));
            return new Rot(true, "cmd", null);
        }
        // cmd 这条路不通：rc 与 out 都留着（ROM 差异全靠这一行定位），并顺手把默认屏复位一次，
        // 兜住旧版本/更早会话在这台机器上留下的整机方向锁。
        Log.w(TAG, head + " ok=0 via=cmd fixed_rc=" + a.rc + " lock_rc=" + b.rc
                + " fixed_out=" + RemoteMain.oneLine(a.out) + " lock_out=" + RemoteMain.oneLine(b.out));
        resetDefaultDisplayRotation("rotate_cmd_rejected");
        return new Rot(false, "none", "cmd_rejected");
    }

    /**
     * 一块屏的方向控制态（{@code free} / {@code lock 0|1} + {@code enabled|disabled|default}）；查不到返回 null。
     *
     * <p>为什么用“不带参数”的 {@code cmd window ... -d <id>} 而不是 {@code dumpsys}：
     * 前者是平台自己打印的**归一化**值（emulator API 36：{@code free}、{@code lock 1}、{@code default}），
     * 解析稳、输出小，而且它对<b>不存在的 displayId 直接报错</b>（rc=255）—— 这正是判断
     * “这个 ROM 到底看不看 {@code -d}”所需的那个信号。dumpsys 的字段名/排版在各 ROM 上都在变。
     */
    private static String rotationStateOf(int displayId) {
        Sh u = shQuiet("cmd window user-rotation -d " + displayId);
        Sh f = shQuiet("cmd window fixed-to-user-rotation -d " + displayId);
        if (!u.ok() || !f.ok()) return null;
        // 只保留单行值（`free` / `lock 1` / `default`）：这个串会直接进日志与对比，不需要换行
        return "user=" + u.out.trim() + " fixed=" + f.out.trim();
    }

    /** 两次 {@link #rotationStateOf} 是否一致（null = 没法比，按“没变”处理，宁可不误杀）。 */
    private static boolean sameRotationState(String before, String after) {
        if (before == null || after == null) return true;
        return before.equals(after);
    }

    /** 把一块屏的方向控制态写回 {@code state}（形态来自 {@link #rotationStateOf}）。 */
    private static boolean restoreRotationState(int displayId, String state) {
        if (state == null) return false;
        int at = state.indexOf(" fixed=");
        if (at < 0) return false;
        String user = state.substring("user=".length(), at).trim();
        String fixed = state.substring(at + " fixed=".length()).trim();
        boolean ok = true;
        if (user.startsWith("lock ")) {
            ok &= sh("cmd window user-rotation -d " + displayId + " lock " + user.substring(5).trim()).ok();
        } else if (user.equals("free")) {
            ok &= sh("cmd window user-rotation -d " + displayId + " free").ok();
        } else {
            ok = false;
        }
        if (fixed.equals("default") || fixed.equals("enabled") || fixed.equals("disabled")) {
            ok &= sh("cmd window fixed-to-user-rotation -d " + displayId + " " + fixed).ok();
        } else {
            ok = false;
        }
        return ok;
    }

    /**
     * <b>无条件</b>把默认屏的方向控制复位成“跟随用户/自动”（释放这块屏时、以及 rotate 失败时调）。
     *
     * <p>为什么释放时也要做：用户关掉窗口之后一定要能拿回自己的手机。任何一种作用域泄漏
     * （{@code -d} 被忽略、旧版本留下 {@code settings put user_rotation}）都会表现为
     * “关窗后手势还是不工作”，而用户不可能自己去改回设置。这一条是最后一道保险，所以**不查状态、直接发**：
     * {@code -d 0 free} / {@code -d 0 default} 对“本来就是自由旋转”的机器是无害的幂等操作。
     * 连带吧 {@code accelerometer_rotation} 也复位：1 = 允许自动旋转，是手机“恢复原样”的默认口径。
     */
    private void resetDefaultDisplayRotation(String why) {
        Sh u = sh("cmd window user-rotation -d " + Display.DEFAULT_DISPLAY + " free");
        Sh f = sh("cmd window fixed-to-user-rotation -d " + Display.DEFAULT_DISPLAY + " default");
        Sh acc = shQuiet("settings put system accelerometer_rotation 1");
        Log.i(TAG, "rcmd: restore_default_display_rotation why=" + why + " display=0"
                + " win=" + winId + " user_free_rc=" + u.rc + " fixed_default_rc=" + f.rc
                + " accel_rc=" + acc.rc + " state=" + rotationStateOf(Display.DEFAULT_DISPLAY));
    }

    /** {@link #rotate} 的结果：{@code ok=0} 时 {@code reason} 直接进协议的 {@code ERR ... reason=}。 */
    static final class Rot {
        final boolean ok;
        /** {@code cmd} / {@code settings} / {@code none}：宿主与日志靠它区分“按屏口径转”与“整机降级”。 */
        final String via;
        final String reason;

        Rot(boolean ok, String via, String reason) {
            this.ok = ok;
            this.via = via;
            this.reason = reason;
        }
    }

    /**
     * 改尺寸/密度（scrcpy 同款事务）：成功 = 新编码器已在 nw×nh 上跑起来、并且**重新吐过 CSD**。
     *
     * <p>为什么必须重发 CSD：换尺寸后 SPS/PPS 里的分辨率变了，宿主的 H.264 解码器必须重新 configure。
     * 不重发就会出现“控制面回 OK、画面永远黑”的假成功（与本轮之前“固定尺寸”而死不出帧是同一类故障）。
     *
     * <p>顺序硬约束（全部踩过）：
     * <ol>
     *   <li><b>先建新的、再接上新面、最后放旧的</b>：VD 任何时候都必须握着一块有效输出面。
     *       {@code setSurface(null)} 会让 SurfaceFlinger <b>永久</b>不再给这块屏合成（黑窗）；
     *       反过来（先 stop 旧编码器再换面）同样会让旧输入面失效后 VD 还指着它。</li>
     *   <li><b>先切字段再 stop 旧编码器</b>：{@code mc != codec} 是残留回调的唯一过滤点。</li>
     *   <li><b>失败整体回滚到旧尺寸</b>：半途状态（新尺寸 + 旧解码器 / 死面）比旧尺寸更差。
     *       回滚也要重建编码器并等 CSD —— 回滚本身失败就如实记原因，让宿主去重建会话。</li>
     * </ol>
     *
     * <p>串行化：一条会话的多窗口共用控制面，RESIZE 本来就只能串行（设备侧单线程 io），
     * 但两条 ctl 连接可能同时发 —— 用 {@code synchronized (this)} 保证“建 → 换 → 放”整段不被插队。
     *
     * <p><b>resize 期间输入通道不排队</b>（这是 8.3 的设备端前提，必须守住）：输入走 {@code ROLE input}
     * 那条独立连接（每连接一个线程，见 {@link RemoteMain#handle}），而 TAP/TOUCH/MULTI/MOUSE/KEY 只读
     * {@code volatile displayId} 再调 {@link RemoteInject}，<b>不取</b>本类这把 {@code synchronized (this)}。
     * 所以持锁做整笔事务（重建编码器 + 等 CSD，100~500ms）不会让注入事件等待。
     * 反过来说：谁把注入路径也包进这把锁，60Hz 触摸就被压到编码器重建的时长上（“拖动时手一卡一卡”）。
     *
     * @return {@code null} = 成功（字段 w/h/dpi 已提交）；否则是失败原因（已回滚到旧尺寸）
     */
    String resize(int nw, int nh, int ndpi) {
        synchronized (this) {
            return resizeLocked(nw, nh, ndpi);
        }
    }

    private String resizeLocked(int nw, int nh, int ndpi) {
        final int ow = w, oh = h, od = dpi;
        final int reqDpi = clampDpi(ndpi);
        final String head = "svc: resize win=" + winId + " req=" + nw + "x" + nh + "@" + reqDpi
                + " old=" + ow + "x" + oh + "@" + od;
        // 事务“时间窗”必须可测：整笔要 100~500ms，只在末尾打一条 ok=1 的话，日志里分不清哪些
        // touch/mouse 落在事务里（A11 的“两路区间重叠”、A12 的“resize 期间仍有注入”都要拿它对齐）。
        Log.i(TAG, head + " begin=1 ctl_serial=1 input_stream=independent");
        if (propInt("debug.macdesk.remote_resize", 1) == 0) {
            // 回滚开关：0 = 设备侧不尝试 RESIZE（宿主按 ERR 自动退回 REOPEN）
            Log.i(TAG, head + " ok=0 reason=disabled prop=debug.macdesk.remote_resize");
            return "resize_disabled";
        }
        if (released || vd == null || codec == null) {
            Log.w(TAG, head + " ok=0 reason=no_screen released=" + (released ? 1 : 0)
                    + " vd=" + (vd == null ? 0 : 1) + " codec=" + (codec == null ? 0 : 1));
            return "no_screen";
        }
        if (nw < 64 || nh < 64 || nw > 4096 || nh > 4096) {
            Log.w(TAG, head + " ok=0 reason=size_out_of_range（允许 64~4096）");
            return "size_out_of_range";
        }
        if (nw == ow && nh == oh && reqDpi == od) {
            Log.i(TAG, head + " ok=1 reason=same_geometry csd_resend=0 enc_restart_ms=0");
            return null;
        }
        if (nw == ow && nh == oh) {
            // 只改密度：像素数没变，编码器尺寸不变 → 不重建（重建纯属免费黑窗）
            try {
                vd.resize(ow, oh, reqDpi);
            } catch (Throwable t) {
                Log.w(TAG, head + " ok=0 reason=vd_resize_failed err="
                        + t.getClass().getSimpleName() + " " + RemoteMain.oneLine(t.getMessage()));
                return "vd_resize_failed";
            }
            dpi = reqDpi;
            Log.i(TAG, head + " ok=1 dpi_only=1 csd_resend=0 enc_restart_ms=0"
                    + " display=" + displayId);
            return null;
        }

        final int genBefore = csdGeneration;
        final long t0 = System.currentTimeMillis();
        String reason = null;
        boolean untouched = false;
        try {
            swapTo(nw, nh, reqDpi);
        } catch (Throwable t) {
            reason = reasonOf(t);
            untouched = t instanceof GeometryFail && !((GeometryFail) t).vdTouched;
        }
        if (reason != null) {
            final long cost = System.currentTimeMillis() - t0;
            Log.w(TAG, head + " ok=0 reason=" + reason + " cost_ms=" + cost);
            Log.w(TAG, "svc: resize rollback win=" + winId + " reason=" + reason
                    + " req=" + nw + "x" + nh + "@" + reqDpi
                    + " keep=" + ow + "x" + oh + "@" + od);
            if (untouched) {
                // 失败发生在“碰 VD 之前”（新编码器建不起来 / 新面接不上）：旧的一对还在正常出帧，
                // 重建反而会白白弄黑一下 —— 什么都不做才是最好的回滚。
                Log.i(TAG, "svc: resize rollback win=" + winId + " ok=1 kept=1 reason=" + reason
                        + " encoder=" + codecName + " display=" + displayId
                        + " csd=" + (csdCached == null ? 0 : csdCached.length)
                        + " cost_ms=" + cost);
                return reason;
            }
            String why = null;
            boolean back = false;
            try {
                swapTo(ow, oh, od);
                back = true;
            } catch (Throwable t2) {
                why = reasonOf(t2);
            }
            if (!back) {
                // 回滚也失败：VD 的尺寸/面与字段已经不一致，这块屏基本废了。
                // 不在这里 release：PUBLIC 屏一 release 里面的 task 会被迁到主屏（“App 跑到手机上”），
                // 而宿主拿到 ERR 后走「重建会话」比我们猜要安全。
                Log.e(TAG, "svc: resize rollback win=" + winId + " ok=0 reason=" + why
                        + " state=" + w + "x" + h + "@" + dpi + " display=" + displayId
                        + " encoder=" + codecName + "（宿主应重建会话）");
                // 回给宿主的原因要能区分“失败了但已回滚”与“失败了且现场已不一致”：
                // 后者宿主只能重建会话，不能对着这块屏继续发命令
                return reason + "_rollback_" + why;
            }
            Log.i(TAG, "svc: resize rollback win=" + winId + " ok=1 keep=" + ow + "x" + oh + "@" + od
                    + " encoder=" + codecName + " display=" + displayId
                    + " csd=" + (csdCached == null ? 0 : csdCached.length)
                    + " cost_ms=" + (System.currentTimeMillis() - t0));
            return reason;
        }
        // 先提交规格再打日志：日志、LIST、matches() 读的都是字段，不能出现“日志说新尺寸、字段还是旧的”
        w = nw;
        h = nh;
        dpi = reqDpi;
        Log.i(TAG, head + " ok=1 csd_resend=" + (csdGeneration > genBefore ? 1 : 0)
                + " enc_restart_ms=" + (System.currentTimeMillis() - t0)
                + " encoder=" + codecName + " display=" + displayId
                + " sink=" + sinkMode() + " dpi_clamped=" + (reqDpi != ndpi ? 1 : 0));
        // 改尺寸/密度后兜一次唤醒：平台有机会在 VD.resize 时把这屏置 OFF（15 Pro 实测过 OFF 状态）
        wakeDisplay("resize");
        return null;
    }

    /**
     * {@link #swapTo} 的失败：{@code vdTouched=false} 表示这次事务**零副作用**
     * （VD 与字段都还是旧的一对，旧编码器照旧在出帧）—— 外层什么都不用做才是最好的回滚，
     * 重建反而会白白弄黑一下并丢一次 CSD。
     */
    private static final class GeometryFail extends Exception {
        final boolean vdTouched;

        GeometryFail(String reason, boolean vdTouched) {
            super(reason);
            this.vdTouched = vdTouched;
        }
    }

    /**
     * 把「编码器 + sink + VD 输出面」整体换到 nw×nh@ndpi；成功返回 = 新编码器已经跑起来并吐过 CSD。
     *
     * <p>失败时抛异常，但保证**字段与 VD 一致**：要么都还是旧的（新的一对就地释放），
     * 要么都已经指向新的一对（旧的一对已释放）—— 所以外层回滚可以无脑再调一次本方法重建。
     *
     * <p>这就是不可能出现“resize 回 OK 但不再出帧”的原因：本方法只在等到新 CSD 后才返回，
     * 否则抛异常 → 调用方回滚 + 回 ERR。
     */
    private void swapTo(int nw, int nh, int ndpi) throws Exception {
        Enc nenc;
        try {
            nenc = buildEncoder(encoderHint(), nw, nh);
        } catch (Throwable t) {
            throw new GeometryFail("encoder_build_failed", false);
        }
        RemoteSink nsink;
        try {
            nsink = RemoteSink.create(this, nw, nh, nenc.surface, null);
        } catch (Throwable t) {
            releaseEncoder(nenc);
            throw new GeometryFail("sink_create_failed", false);
        }
        try {
            // ① 先把新面接到 VD 上：VD 短暂“没有消费者”是可以恢复的，反过来则不行（见 resize 注释）
            vd.setSurface(nsink.surface());
        } catch (Throwable t) {
            Log.w(TAG, "svc: resize step=vd_setSurface win=" + winId
                    + " err=" + t.getClass().getSimpleName() + " " + RemoteMain.oneLine(t.getMessage()));
            // VD 还握着旧面、旧编码器照旧在跑 → 这次失败零副作用
            releaseSinkObj(nsink);
            releaseEncoder(nenc);
            throw new GeometryFail("vd_setsurface_failed", false);
        }
        // ② 字段切到新的一对（旧编码器的回调从此被 mc != codec 过滤掉），再放旧的（先 sink 后 encoder）
        RemoteSink osink = sink;
        Enc old = currentEncoder();
        adoptEncoder(nenc);
        sink = nsink;
        releaseSinkObj(osink);
        releaseEncoder(old);
        // ③ 改 VD 尺寸/密度：失败时字段与 VD 已经都指向新的一对，外层回滚会整体重建
        try {
            vd.resize(nw, nh, ndpi);
        } catch (Throwable t) {
            Log.w(TAG, "svc: resize step=vd_resize win=" + winId + " req=" + nw + "x" + nh + "@" + ndpi
                    + " err=" + t.getClass().getSimpleName() + " " + RemoteMain.oneLine(t.getMessage()));
            throw new GeometryFail("vd_resize_failed", true);
        }
        try {
            startEncoder();
        } catch (Throwable t) {
            Log.w(TAG, "svc: resize step=encoder_start win=" + winId
                    + " err=" + t.getClass().getSimpleName() + " " + RemoteMain.oneLine(t.getMessage()));
            throw new GeometryFail("encoder_start_failed", true);
        }
        // ④ 必须等到新 CSD：这一行是整个事务“真成功”的唯一判据
        if (sink.feedsEncoder()) {
            String noCsd = awaitCsd();
            if (noCsd != null) throw new GeometryFail("csd_" + noCsd, true);
        } else {
            // 诊断档（imagereader）：帧不进编码器，等 CSD 必然超时
            logSink("resize_skip_csd_wait");
        }
    }

    /**
     * resize 时沿用当前编码器名：回退到软件编码器之后<b>不要</b>再去撞那只静默不出帧的硬件编码器。
     *
     * @return {@code null} = 用平台默认（还没建成过任何编码器）
     */
    private String encoderHint() {
        String n = codecName;
        return n == null || n.isEmpty() || "平台默认".equals(n) ? null : n;
    }

    /**
     * 把异常翻成一条可 grep 的短原因（日志 key=value 的 value 里不许有空格）。
     *
     * <p>我们自己抛的 {@code encoder_start_failed} / {@code csd_no_output_format} 之类直接放行，
     * 系统异常只留类名：原文进不了 {@code reason=} 里（否则宿主/脚本 grep 断掉）。
     */
    private static String reasonOf(Throwable t) {
        if (t == null) return "unknown";
        if (t instanceof MediaCodec.CodecException) return "codec_exception";
        String m = t.getMessage();
        if (m != null && m.matches("[a-z0-9_]+")) return m;
        return t.getClass().getSimpleName();
    }

    /** 是不是同一块屏（规格 + 目标 App 全一致）：决定 OPEN 是复用还是重建。 */
    boolean matches(int w, int h, int dpi, String pkg, String act, int user) {
        return this.w == w && this.h == h && this.dpi == dpi
                && eq(this.pkg, pkg) && eq(this.activity, act) && this.userId == user;
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    /** 结束这块屏上的 App（进程被杀后屏会被系统移除，task 不先清掉就会被迁到主屏）。 */
    Sh stopApps() {
        return sh("am force-stop --user " + userId + " " + pkg);
    }

    void release() {
        // 与 resize/setDpi 共用这把锁：它们持有字段（w/h/dpi/codec/sink/vd）做整笔事务，
        // release 不加锁就会插进 swapTo 的"切字段"与"起编码器"之间 —— 释放刚被挂上去的新 sink/编码器，
        // 再把一块已释放的面接回 VD，结果 NPE 回滚 + 那份新 sink（gl 档含 EGL window surface /
        // SurfaceTexture / 渲染线程）永远没 owner（每撞一次泄一份）。两条 ctl 连接才可达，
        // 现实入口是 probe 自己一条会话与多窗口/重连重叠。
        synchronized (this) {
            released = true;
            try {
                if (vd != null) vd.release();
            } catch (Throwable t) {
                Log.w(TAG, "release 失败 win=" + winId, t);
            }
            vd = null;
            // 顺序：先放 VD（它会停用输出面）→ 再放 sink（gl 档的 EGL window surface 建在编码器输入面上）
            // → 最后停编码器；反过来会让 EGL 拿着已失效的 window 队列
            releaseSink();
            releaseCodec();
        }
        Log.i(TAG, "release win=" + winId + " display=" + displayId + " released=" + (released ? 1 : 0));
        // 关窗时把默认屏的**输入焦点**和**方向控制**都拿回手机。
        // 为什么要补焦点这一条：开窗时虽然做过一次 focusDefaultDisplay("open")，但用户在窗口里
        // 点时注入会把 ATM 的 focusedTask 再指回虚拟屏，关窗后没人再拉回来 —— 用户的体感就是
        // 「开过远端 App 之后手机的全面屏手势就永久失效了」。这里必须放在 vd.release() **之前**
        // 判断（displayId 还有效），所以本函数开头先记录一次。
        if (displayId >= 0 && displayId != Display.DEFAULT_DISPLAY) {
            focusDefaultDisplay("release");
        }
        // 释放这块屏时**无条件**把默认屏的方向控制复位一次（不查状态，见 resetDefaultDisplayRotation）。
        // 放在 synchronized 外：两条 shell 往返（几十到几百毫秒）不该占着像素事务的锁。
        // 放在这里的理由：用户关窗的第一件事就是拿回自己的手机 —— 只要这块屏上发生过任何作用域泄漏
        // （-d 被忽略 / 旧版本留过 settings put），这一条就是“关窗后手势一定能用”的兜底。
        resetDefaultDisplayRotation("release");
    }

    /**
     * 一条 shell 命令的结果：退出码 + 合并后的输出（stdout 与 stderr）。
     *
     * <p>为什么要把它带回来：{@code am start} 失败（包不存在、被 SELinux 拒、user 不存在）时，
     * 旧代码只把 rc 写进日志、OPEN 照旧回 {@code OK open}，宿主拿到的是"建屏成功"，用户看到空白窗口
     * 且没有任何错误线索。调用方据此回 {@code ERR}。
     */
    static final class Sh {
        /** waitFor 超时的专用 rc（与 shell 的退出码不重叠：shell 只会给 0~255 或 128+n）。 */
        static final int RC_TIMEOUT = -2;
        /** 进程都没能起来。 */
        static final int RC_NO_PROCESS = -3;

        final int rc;
        final String out;
        final long costMs;

        Sh(int rc, String out, long costMs) {
            this.rc = rc;
            this.out = out;
            this.costMs = costMs;
        }

        boolean ok() {
            return rc == 0;
        }

        String describe() {
            return "rc=" + rc + " cost_ms=" + costMs + " out=" + RemoteMain.oneLine(out);
        }
    }

    /** 单条 shell 命令的上限：超过就杀进程并回 rc={@link Sh#RC_TIMEOUT}。 */
    private static final long SH_TIMEOUT_MS = 15000;

    /**
     * 执行一条 shell 命令，返回 rc + 合并输出（shell 身份里 am/input 都可用）。
     *
     * <p>三个必须：
     * <ul>
     *   <li>{@code redirectErrorStream(true)}：不合并的话 stderr 没人读，子进程写满 64KB 管道后会阻塞，
     *       而 {@code waitFor()} 永远等下去 —— 这条连接之后的所有命令（含 CLOSE）都不再被处理，
     *       宿主只看到一个莫名的 30s 读超时。这是 Java {@code exec} 的经典死锁。</li>
     *   <li>读输出放在独立线程、调用线程只做带超时的 {@code waitFor}：合并后的输出也可能很长
     *       （{@code am start -W} 会打印 intent/耗时），在同一线程里边读边等同样会互相卡住。</li>
     *   <li>超时必杀进程：ctl 线程是串行的，一条挂死的命令等于整条控制面挂死。</li>
     * </ul>
     */
    static Sh sh(String cmd) {
        return sh(cmd, true);
    }

    /**
     * 不记日志的 {@link #sh(String)}：诊断探针（每 5s 一次 dumpsys/screencap）走这个。
     *
     * <p>为什么要分开：{@code sh()} 会把整条命令和输出都打进 logcat，探针每轮两条 dumpsys 会把
     * 真正有用的建屏/编码器日志冲掉，真机上 grep 起来反而更难判。
     */
    static Sh shQuiet(String cmd) {
        return sh(cmd, false);
    }

    private static Sh sh(String cmd, boolean log) {
        long t0 = System.currentTimeMillis();
        Process p;
        try {
            p = new ProcessBuilder("/system/bin/sh", "-c", cmd)
                    .redirectErrorStream(true)
                    .start();
        } catch (Throwable t) {
            if (log) Log.w(TAG, "sh 起不来 cmd=" + cmd + " err=" + t.getClass().getSimpleName());
            return new Sh(Sh.RC_NO_PROCESS, String.valueOf(t.getMessage()), 0);
        }
        final Process proc = p;
        final ByteArrayOutputStream bos = new ByteArrayOutputStream();
        Thread reader = new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] buf = new byte[4096];
                try {
                    InputStream in = proc.getInputStream();
                    int n;
                    while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                } catch (Throwable ignore) {
                    // 进程被 destroyForcibly 时管道先关，这里抛 IOE 是正常的
                }
            }
        }, "sh-reader");
        reader.setDaemon(true);
        reader.start();

        int rc;
        boolean finished;
        try {
            finished = p.waitFor(SH_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            finished = false;
        }
        if (finished) {
            rc = p.exitValue();
        } else {
            rc = Sh.RC_TIMEOUT;
            try {
                p.destroyForcibly();
            } catch (Throwable ignore) {
            }
        }
        try {
            // 进程已经结束（或被杀）→ 管道很快 EOF；最多等 200ms 收已到的输出，不把 ctl 线程押在这里
            reader.join(200L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        long cost = System.currentTimeMillis() - t0;
        String out = new String(bos.toByteArray(), StandardCharsets.UTF_8);
        if (log) {
            Log.i(TAG, "sh rc=" + rc + " cost_ms=" + cost + " cmd=" + cmd
                    + " out=" + RemoteMain.oneLine(out));
        }
        return new Sh(rc, out, cost);
    }
}
