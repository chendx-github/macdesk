package com.macwin.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.os.SystemClock;
import android.util.Log;
import android.view.TextureView;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;

import com.macwin.app.probe.FrameStats;

/**
 * L1 窗口层：[2..n] 每个窗口一个，View 树的兄弟顺序 = 窗口 z-order。
 *
 * <p>子 View 顺序（后加的在上）：
 * <pre>
 *   [0] under   —— 阴影 / 内容底色 / 占位与错误态（{@link MacWindow#drawUnder}）
 *   [1] texture —— guest 内容：frame_transport=surface_texture 时的 TextureView（仅 guest 窗口）
 *   [2] over    —— 边框 / 控制台把手 / 缩放手柄（{@link MacWindow#drawOver}）
 * </pre>
 * 三层共用 {@link MacWindow#computeFrame}，几何永远一致。把手/边框放在纹理**之上**，
 * 所以窗口内容铺满时控制台入口仍然看得见、点得到。
 *
 * <p>非纹理路径（{@code legacy_canvas} 或 {@code frame_transport=image_reader}）没有 TextureView：
 * under 用 {@link DesktopView#contentRenderer} 给的渲染器把镜像帧画进 canvas，视觉与 V4 一致。
 *
 * <p><b>背压观测</b>：TextureView 的消费端是 HWUI（updateTexImage 由它调），App 无法自己控队列；
 * 这里只**观测**：{@code buf→update} = 收到 update 的时刻 − 该 buffer 的时间戳（{@link SurfaceTexture#getTimestamp}），
 * 「唯一新帧率」= 时间戳变化的次数/秒，以及 producer 停顿代理（相邻两帧入队间隔 >100ms）。
 */
class WindowLayer extends FrameLayout {

    private static final String TAG = "MacDeskFrame";
    private static final long LOG_INTERVAL_MS = 2000L;
    /** producer 停顿代理阈值：相邻两帧入队间隔超过它，说明那段时间屏幕没有新内容。 */
    private static final long STALL_PROXY_NS = 100_000_000L;

    private final DesktopView ctl;
    private final MacWindow window;
    private final View under;
    private final View over;

    private TextureView texture;
    private VirtualAppDisplay textureGuest;

    private final RectF frame = new RectF();
    private final RectF lastFrame = new RectF();
    private final RectF slot = new RectF();
    private boolean haveLastFrame;
    private int lastStateKey;
    private float outlineRadius = -1f;

    // 纹理模式的帧观测（只用采样，不影响渲染）
    private final FrameStats inputToFrame = new FrameStats();
    private final FrameStats bufToUpdate = new FrameStats();
    private final FrameStats newFrameInterval = new FrameStats();
    private long lastBufferTs;
    private long newFrames;
    private long staleUpdates;
    private long stallProxy;
    private long statsStartedAt;
    private long lastLatencyLogAt;

    /**
     * 等首帧时的「踢一脚」。
     *
     * <p>HWUI 把 TextureView 的内容缓存成 RenderNode：没有 invalidate 就不会重跑
     * {@code TextureView.onDraw → applyUpdate → updateTexImage}，于是 SurfaceTexture 里
     * 已经排队的帧永远不会被取出来 —— 表现就是「窗口是黑的、new_fps=0」（换 Surface /
     * 重新接管虚拟屏输出时实测过）。
     * 这里在「还没有帧」期间主动 invalidate 这个 View（只重录它自己的 display list，代价很小），
     * 拿到首帧后自然停止。
     */
    private final Runnable frameKick = new Runnable() {
        @Override
        public void run() {
            if (texture == null || textureGuest == null) return;
            if (textureGuest.hasFrame()) return;
            texture.invalidate();
            if (++kickCount < 30) postDelayed(this, 100L);
        }
    };
    private int kickCount;

    private final Runnable statsTick = new Runnable() {
        @Override
        public void run() {
            if (!isAttachedToWindow()) return;   // 窗口层已移除：别让计时器跟着泄漏
            logStats();
            postDelayed(this, LOG_INTERVAL_MS);
        }
    };

    WindowLayer(Context c, DesktopView ctl, MacWindow window) {
        super(c);
        this.ctl = ctl;
        this.window = window;
        setClickable(false);
        setFocusable(false);

        under = new View(c) {
            @Override
            protected void onDraw(Canvas canvas) {
                window.drawUnder(canvas, ctl.ui(), ctl.contentRenderer(window));
            }
        };
        over = new View(c) {
            @Override
            protected void onDraw(Canvas canvas) {
                window.drawOver(canvas, ctl.ui());
            }
        };
        addView(under, match());
        addView(over, match());

        VirtualAppDisplay g = ctl.guestOf(window);
        if (g != null && g.usesTexture()) attachTexture(g);
    }

    MacWindow window() {
        return window;
    }

    private static LayoutParams match() {
        return new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);
    }

    // ------------------------------------------------------------ 每帧同步

    /**
     * 每帧由 DesktopView 调用（绘制前）：几何变了就让 chrome 重画，并把纹理摆到内容槽位上。
     *
     * 动画只在 drag/open/minimize 期间发生，静止时这里只做一次 RectF 比较，不产生重绘。
     */
    void sync() {
        int alpha = window.computeFrame(frame);
        if (alpha <= 3) {
            // ★ 挂起/最小化/关闭动画：整窗不可见。
            // texture 设 INVISIBLE（HWUI 停 updateTexImage，BQ 填满但进程活着）；
            // under/over 必须 invalidate —— 它们的 onDraw 调 drawUnder/drawOver，
            // 这两个方法在 alpha<=3 时 return（不画），但 HWUI 缓存了上一帧的 RenderNode，
            // 不 invalidate 就会继续显示旧内容 → "关窗后窗口还显示着"。
            if (texture != null) texture.setVisibility(INVISIBLE);
            under.postInvalidate();
            over.postInvalidate();
            return;
        }
        boolean changed = !haveLastFrame || !frame.equals(lastFrame);
        if (changed) {
            lastFrame.set(frame);
            haveLastFrame = true;
        }
        // chrome 的内容也会变（live/焦点/错误文案），不只是几何。
        // ★ badge 不在这个 key 里：它字段名写着“标题栏徽标”，但 under/over 两层一笔都不画它
        //   （grep 全仓：只有 DesktopView 写、只有本行读），而远端窗口的 badge 是 describe() 的
        //   字符串，里面带 decoded/dropped 计数器 —— 每帧都变，于是**静止的窗口也每帧重录两整窗的
        //   chrome**（阴影+渐变）。拿掉它不影响任何像素，只是不再把计数器当重绘理由。
        int stateKey = (window.live ? 1 : 0) | (window.focused ? 2 : 0)
                | (window.hovered ? 4 : 0) | (window.maximized ? 8 : 0)
                | (window.guestError == null ? 0 : window.guestError.hashCode())
                | (window.pausedReason == null ? 0 : window.pausedReason.hashCode());
        if (changed || stateKey != lastStateKey) {
            lastStateKey = stateKey;
            // 从 draw 过程里改子 View 的脏标记会被打断，用 postInvalidate 排到下一帧
            under.postInvalidate();
            over.postInvalidate();
            // ★ 纹理的裁剪区（drawChild 里的 clipPath）是烘在本容器 display list 里的：
            //   只 invalidate 子 View 不会重录它，于是窗口一移动/全屏，旧裁剪区就留在原地
            //   把画面裁没了（实测：拖动后窗口里只剩深色底色、App 画面全不见）。
            if (changed) invalidate();
        }
        if (texture == null) return;

        MacWindow.guestSlot(frame, window.guestAspect, slot);
        VirtualAppDisplay g = textureGuest;
        if (g != null) applyVdSize(g);
        // 纹理摆放：VD 的 buffer 方向永远是档案方向（竖），App 请求横屏时是**平台把内容转进 buffer**，
        // 所以这里要把 TextureView 反向旋转回来，并按旋转后的有效像素算缩放。
        // 与触摸换算共用**同一份**几何（MacWindow.texGeom）：旋转 + 等比缩放 + 居中偏移
        int rot = window.rot;
        float vw = g != null ? g.vdW() : slot.width();
        float vh = g != null ? g.vdH() : slot.height();
        float[] gm = MacWindow.texGeom(slot, rot, vw, vh, window.liveCover);
        float s = gm[0], offX = gm[1], offY = gm[2];
        texture.setVisibility(VISIBLE);
        texture.setPivotX(0f);
        texture.setPivotY(0f);
        texture.setRotation(viewRotationDeg(rot));
        texture.setScaleX(s);
        texture.setScaleY(s);
        // 绕 pivot(0,0) 旋转后 bounding box 会跑到负坐标，按 rot 补平移（再叠加居中偏移）
        float sx = s, sy = s;
        switch (rot) {
            case 1:   // -90°：本地 (x,y) → (y, -x)
                texture.setX(slot.left + offX);
                texture.setY(slot.top + offY + s * vw);
                break;
            case 3:   // +90°：本地 (x,y) → (-y, x)
                texture.setX(slot.left + offX + s * vh);
                texture.setY(slot.top + offY);
                break;
            case 2:   // 180°
                texture.setX(slot.left + offX + s * vw);
                texture.setY(slot.top + offY + s * vh);
                break;
            default:
                texture.setX(slot.left + offX);
                texture.setY(slot.top + offY);
                break;
        }
        // alpha 只在动画期间 <1：HWUI 为此要开离屏合成，静止时必须是 1.0（wiki: 有 -21% 代价）
        float a = alpha / 255f;
        if (texture.getAlpha() != a) texture.setAlpha(a);

        float r = window.maximized ? 0f : ctl.ui().dp(6f);
        float scaled = sx > 0.01f ? r / sx : r;
        if (Math.abs(scaled - outlineRadius) > 0.5f) {
            outlineRadius = scaled;
            texture.invalidateOutline();
        }
    }

    /** View.rotation 的方向：把“被平台转过的内容”反相回来。 */
    private static float viewRotationDeg(int rot) {
        switch (rot) {
            case 1: return -90f;
            case 2: return 180f;
            case 3: return 90f;
            default: return 0f;
        }
    }

    /**
     * 每帧重建的裁剪路径（{@link #drawChild} 里用）。
     *
     * <p>拖动时本容器每帧都要重录（裁剪区烘在 display list 里，见 {@code sync()} 的说明），
     * 所以这条路径每帧都会被用一次 —— 提到字段上只 {@code reset()}，不再每帧 new + GC。
     */
    private final Path clipPath = new Path();

    /**
     * 纹理**一律裁剪在窗口外框内**（兜底）。
     *
     * <p>几何正确时槽位本身就等于窗口内区，裁不裁一样；但 resize 事务中间、横屏冻结几何、
     * 以及以后改几何时都会出现“纹理比窗口大”的帧。纹理层是画在全屏容器上的，没有这层裁剪
     * 的话多出来的部分会直接盖到壁纸/任务栏上（用户报的“画面溢出窗口”就是这么来的）。
     */
    @Override
    protected boolean drawChild(Canvas canvas, View child, long drawingTime) {
        if (texture == null || child != texture) {
            return super.drawChild(canvas, child, drawingTime);
        }
        int sc = canvas.save();
        Path clip = clipPath;
        clip.reset();
        float r = window.maximized ? 0f : ctl.ui().dp(6f);
        clip.addRoundRect(frame, r, r, Path.Direction.CW);
        canvas.clipPath(clip);
        boolean ok = super.drawChild(canvas, child, drawingTime);
        canvas.restoreToCount(sc);
        return ok;
    }

    // ------------------------------------------------------------ 纹理槽位

    /**
     * resize 事务的第 ① 步：把 TextureView 的布局尺寸改成新的 VD 像素。
     *
     * <p><b>只能 setLayoutParams</b>：removeView+addView 或重建 TextureView 会触发
     * {@code onSurfaceTextureDestroyed} → 释放 guest Surface → SurfaceFlinger 不再给这块屏
     * 出新 buffer（永久黑窗，wiki 2026-11-22 段实测）。所以尺寸变更一律走这条，
     * 且 TextureView 全程保持可见（不 INVISIBLE/GONE，那会改变生命周期）。
     */
    /** 已排队但还没执行的 LayoutParams 目标（避免每帧 post 一次）。 */
    private int pendingLpW = -1, pendingLpH = -1;

    private void applyVdSize(final VirtualAppDisplay g) {
        if (texture == null) return;
        final int w = g.vdW(), h = g.vdH();
        android.view.ViewGroup.LayoutParams lp = texture.getLayoutParams();
        if (lp == null) return;
        if (lp.width == w && lp.height == h) return;
        if (w == pendingLpW && h == pendingLpH) return;
        pendingLpW = w;
        pendingLpH = h;
        // ★ 必须 post 到下一帧：本方法由 DesktopView.onDraw → pushLayerState → sync() 调用，
        // 在 draw 过程中 requestLayout 会被系统丢弃（"requestLayout improperly called"），
        // 表现就是 resize 永远等不到 onSizeChanged、只能等 timeout 兜底。
        post(new Runnable() {
            @Override
            public void run() {
                if (texture == null) return;
                android.view.ViewGroup.LayoutParams p = texture.getLayoutParams();
                pendingLpW = pendingLpH = -1;
                if (p == null || (p.width == w && p.height == h)) return;
                p.width = w;
                p.height = h;
                texture.setLayoutParams(p);
                Log.i(TAG, "resize layout 改 LayoutParams win=" + window.title + " " + w + "x" + h);
            }
        });
    }

    private void attachTexture(final VirtualAppDisplay g) {
        textureGuest = g;
        texture = new TextureView(getContext()) {
            @Override
            protected void onSizeChanged(int w, int h, int ow, int oh) {
                super.onSizeChanged(w, h, ow, oh);
                // outline 只在 invalidateOutline 时重算：尺寸变了必须重算，否则空 outline 会把内容裁光
                invalidateOutline();
                // ② 视图尺寸变了 → 立刻把默认 buffer 尺寸钉成同一对数值；
                // 接着才通知虚拟屏发 AIDL resize（③）。顺序反了会有一帧「新 buffer 旧尺寸」的错位。
                SurfaceTexture st = getSurfaceTexture();
                if (st != null) st.setDefaultBufferSize(w, h);
                if (textureGuest != null) textureGuest.onBufferResized(w, h);
            }
        };
        texture.setOpaque(false);
        texture.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                float r = outlineRadius > 0f ? outlineRadius : 0f;
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), r);
            }
        });
        texture.setClipToOutline(true);
        texture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                // 布局尺寸 = VD 尺寸，默认 buffer 尺寸与 VD 输出恒等 → 重连重建也不会变 1:1
                Log.i(TAG, "纹理槽位就绪 " + window.title + " view=" + w + "x" + h
                        + " vd=" + g.vdW() + "x" + g.vdH());
                g.attachGuestSurface(st);
                statsStartedAt = SystemClock.elapsedRealtime();
                removeCallbacks(statsTick);
                postDelayed(statsTick, LOG_INTERVAL_MS);
                kickFrames();
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
                Log.i(TAG, "纹理槽位尺寸变化 " + window.title + " " + w + "x" + h);
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                Log.i(TAG, "纹理槽位销毁 " + window.title);
                removeCallbacks(statsTick);
                removeCallbacks(frameKick);
                g.detachGuestSurface();
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) {
                onTextureUpdated(st);
            }
        });
        // 布局尺寸钉死成**当前虚拟屏尺寸**（缩放交给 View 变换）：TextureView 只在尺寸变化时
        // 覆写 SurfaceTexture 的默认 buffer 尺寸，钉死之后它永远与 VD 输出一致。
        // 插在 over **之前**：边框/控制台把手/缩放手柄必须压在纹理之上。
        addView(texture, indexOfChild(over),
                new LayoutParams(g.vdW(), g.vdH()));
    }

    /** 开始等首帧（新窗口、或虚拟屏输出换了一块 Surface 时）。 */
    private void kickFrames() {
        removeCallbacks(frameKick);
        kickCount = 0;
        post(frameKick);
    }

    private void onTextureUpdated(SurfaceTexture st) {
        long now = System.nanoTime();
        long ts = st.getTimestamp();
        if (ts == lastBufferTs) {
            staleUpdates++;          // HWUI 重画了同一帧：消费端没拿到新内容
            return;
        }
        newFrames++;
        if (textureGuest != null) {
            long inAt = textureGuest.inputAtNs();
            if (inAt > 0) {
                long dt = now - inAt;
                if (dt >= 0 && dt < 2_000_000_000L) {
                    inputToFrame.add(dt);
                    // 逐样本一行：release gate 的"点击→首个可见变化"就是拿这些样本算分位数。
                    // 拖动时每个 MOVE 都会产生样本，所以限速 5 行/秒，避免刷爆 logcat。
                    long at = SystemClock.elapsedRealtime();
                    if (at - lastLatencyLogAt >= 200L) {
                        lastLatencyLogAt = at;
                        Log.i(TAG, "click_latency win=" + window.title + " ms=" + fmt(dt / 1e6));
                    }
                }
                textureGuest.clearInputMark();
            }
        }
        if (ts > 0) {
            long lag = now - ts;
            if (lag >= 0 && lag < 1_000_000_000L) bufToUpdate.add(lag);
            if (lastBufferTs > 0 && ts > lastBufferTs) {
                long iv = ts - lastBufferTs;
                newFrameInterval.add(iv);
                if (iv > STALL_PROXY_NS) stallProxy++;
            }
        }
        lastBufferTs = ts;
        // 采样 producer 给的纹理坐标变换（不参与渲染，只用来发现 buffer 几何不匹配）
        try {
            st.getTransformMatrix(texMatrix);
            texM0 = texMatrix[0];
            texM4 = texMatrix[5];
        } catch (Throwable ignore) {
        }
        // 2026-11-22 A/B 实测：在这里主动 postInvalidateOnAnimation 对 buf_p50 / input_to_frame
        // **没有可测差异**（HWUI 收到新帧本来就会自己 invalidate），所以不加，省一次无效失效。
        if (textureGuest != null) textureGuest.onTextureFrame();
    }

    private void logStats() {
        if (texture == null) return;
        long now = SystemClock.elapsedRealtime();
        double secs = statsStartedAt == 0 ? 0 : Math.max(0.001, (now - statsStartedAt) / 1000.0);
        // tex_matrix 是 producer 给的纹理坐标变换（0/4 元素为 X/Y 缩放）。
        // 正常情况下 VirtualDisplay 输出与 View 尺寸恒等 → 应为 1/1；
        // 若不等于 1，说明 producer 实际 buffer 几何与我们的默认值不一致（ChatGPT 第 8 轮 Q1
        // 提醒的“OEM 取整 / buffer 尺寸不匹配”最早信号，不用肉眼看也能发现）。
        Log.i(TAG, "win=" + window.title
                + " mode=" + ctl.frameTransport()
                + " host_fps=" + String.format(java.util.Locale.US, "%.1f", ctl.fps())
                + " new_fps=" + String.format(java.util.Locale.US, "%.1f", newFrames / secs)
                + " input_to_frame_" + inputToFrame.p50p95()
                + " buf_" + bufToUpdate.p50p95()
                + " frame_iv_p50=" + fmt(newFrameInterval.percentileMs(0.50))
                + "ms stale_updates=" + staleUpdates
                + " tex_matrix=" + String.format(java.util.Locale.US, "%.3f", texM0)
                + "/" + String.format(java.util.Locale.US, "%.3f", texM4)
                + " vd=" + (textureGuest == null ? "-" : textureGuest.vdW() + "x" + textureGuest.vdH())
                + " stall_proxy=" + stallProxy + "(>" + (STALL_PROXY_NS / 1_000_000) + "ms)");
        newFrames = 0;
        staleUpdates = 0;
        stallProxy = 0;
        statsStartedAt = now;
        bufToUpdate.reset();
        newFrameInterval.reset();
        inputToFrame.reset();
    }

    /** 最近一次 SurfaceTexture 变换矩阵的 X/Y 缩放（1/1 = buffer 与 view 尺寸恒等）。 */
    private float texM0 = 1f, texM4 = 1f;
    private final float[] texMatrix = new float[16];

    private static String fmt(double v) {
        if (v < 0 || Double.isNaN(v) || Double.isInfinite(v)) return "-";
        return String.format(java.util.Locale.US, "%.2f", v);
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(statsTick);
        removeCallbacks(frameKick);
        super.onDetachedFromWindow();
    }
}