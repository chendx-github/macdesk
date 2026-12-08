package com.macwin.app.remote;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@code debug.macdesk.remote_sink=gl} 档：VD → {@link SurfaceTexture} → EGL/GLES → 编码器输入面。
 *
 * <p><b>为什么这条能救真机</b>：默认档把编码器输入面直接交给 VirtualDisplay，让 SurfaceFlinger 跨进程往
 * shell 进程里那只 codec 的输入队列里写 buffer。真机（HyperOS）上这条路径「建得起来、一帧都不来」；
 * scrcpy 用的则是「SF 往一块普通 surface（SurfaceTexture 的消费端）合成 → 我们自己的 GL 上下文把纹理
 * 画到 {@code eglCreateWindowSurface(codec.getInputSurface())} 上」。这里就是 scrcpy 那条路的 Android Java 版：
 * 同进程、同一个 EGL 线程，编码器只看到普通的 window surface。
 *
 * <p><b>线程模型</b>（决定了丢帧行为）：
 * <ul>
 *   <li>一个 GL 线程 {@code sink-gl-<win>}：EGL 上下文、SurfaceTexture、绘制、{@code eglSwapBuffers}
 *       全在这条线程上（`updateTexImage` 要求创建 SurfaceTexture 的那个上下文在当前线程）。</li>
 *   <li>{@code onFrameAvailable} 也投在这条线程上。用 {@link AtomicBoolean} 做合并：不管上游来了多少帧，
 *       队列里最多只有一个待渲染任务，渲染时 {@code updateTexImage} 取最新帧 —— <b>丢掉的是视频帧，
 *       不会给编码器/控制面增加任何阻塞</b>。{@code eglSwapBuffers} 可能因为编码器缓冲满而等，
 *       等的是这条 GL 线程，编码器的回调线程照常跑（真堵住时由 {@code RemoteVideo} 丢帧兜底）。</li>
 *   <li>释放也在 GL 线程上做（EGL 资源与上下文同线程销毁），调用方最多等 2s 后照常往下走
 *       （宁可泄漏一个 EGL 上下文，也不能让 CLOSE/STOP 卡在控制面线程上）。</li>
 * </ul>
 *
 * <p>不做旋转/裁剪：VD 尺寸 == 编码尺寸（{@link RemoteScreen} 本轮固定每窗口尺寸），
 * 只把 SurfaceTexture 的变换矩阵乘到纹理坐标上（不同 GPU 的排布差异由它归一化）。
 */
final class RemoteGlSink extends RemoteSink {

    /**
     * {@code EGL_RECORDABLE_ANDROID}：告诉驱动这块 window surface 会被编码器消费
     * （部分实现不加会拿到一个不能录的配置）。SDK 的 EGL14 里没有这个常量，值与 NDK 一致。
     */
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    /** 全屏四边形（triangle strip）：位置 + 纹理坐标。纹理坐标原点在左上，与 SurfaceTexture 一致。 */
    private static final float[] QUAD_POS = {
            -1f, -1f,
            1f, -1f,
            -1f, 1f,
            1f, 1f,
    };
    /**
     * 纹理坐标：与 {@link #QUAD_POS} 一一对应（左下、右下、左上、右上）。
     *
     * <p><b>为什么不能再手工把 V 翻过来</b>：{@code SurfaceTexture.getTransformMatrix()} 已经把
     * "纹理原点在左下 vs 图像原点在左上"这件事翻在矩阵里了（Grafika 的 FULL_RECTANGLE_TEX_COORDS
     * 也是 (0,0),(1,0),(0,1),(1,1) 再乘矩阵）。原来这里是 (0,1),(1,1),(0,0),(1,0)，
     * 等于**翻两次** ⇒ 编码出去的画面上下颠倒。
     * 真机实测：Xiaomi Mi 5 上远端窗口画面整体倒过来，改成不翻转后正常。
     */
    private static final float[] QUAD_TEX = {
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f,
    };

    private static final String VERTEX_SHADER =
            "attribute vec4 aPos;\n"
                    + "attribute vec2 aTex;\n"
                    + "uniform mat4 uTexMatrix;\n"
                    + "varying vec2 vTex;\n"
                    + "void main() {\n"
                    + "  gl_Position = aPos;\n"
                    + "  vTex = (uTexMatrix * vec4(aTex, 0.0, 1.0)).xy;\n"
                    + "}\n";

    /** 顶点/纹理坐标各一份直接缓冲（只读、从不变）：每帧再 allocate 会白烧 GC。 */
    private static final FloatBuffer POS_BUFFER = floatBuffer(QUAD_POS);
    private static final FloatBuffer TEX_BUFFER = floatBuffer(QUAD_TEX);

    private static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n"
                    + "precision mediump float;\n"
                    + "varying vec2 vTex;\n"
                    + "uniform samplerExternalOES sTex;\n"
                    + "void main() {\n"
                    + "  gl_FragColor = texture2D(sTex, vTex);\n"
                    + "}\n";

    /** 每 5s 一条 {@code remote sink=gl frames=… fps≈…}：grep 一条就知道这条路有没有在跑。 */
    private static final long STAT_MS = 5000L;
    private static final int MAX_STAT_ROUNDS = 24;

    private final Surface codecSurface;
    private final int encW;
    private final int encH;

    private HandlerThread thread;
    private Handler handler;

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private int textureId;
    private int program;
    private int uTexMatrix;
    private SurfaceTexture surfaceTexture;
    private Surface surface;

    private final float[] texMatrix = new float[16];
    private final AtomicBoolean renderPending = new AtomicBoolean();
    private int swapErrors;
    private int statRounds;
    private long lastStatFrames;
    private long lastStatAtMs = SystemClock.uptimeMillis();

    private RemoteGlSink(int winId, int w, int h, int encW, int encH, Surface codecSurface) {
        super(MODE_GL, winId, w, h);
        this.encW = encW;
        this.encH = encH;
        this.codecSurface = codecSurface;
    }

    /**
     * 建一档 gl；失败返回 {@code null}（调用方回落 codec 档）。
     *
     * <p>同步等初始化完成：VD 的输出面必须在这一步就拿到，不能「先建屏再补挂」。
     */
    static RemoteGlSink create(int winId, int w, int h, int encW, int encH, Surface codecSurface) {
        RemoteGlSink s = new RemoteGlSink(winId, w, h, encW, encH, codecSurface);
        try {
            s.startGl();
            Log.i(TAG, "remote sink=gl start win=" + winId + " " + w + "x" + h
                    + " enc=" + encW + "x" + encH);
            return s;
        } catch (Throwable t) {
            Log.w(TAG, "remote sink=gl 初始化失败 win=" + winId
                    + " err=" + t.getClass().getSimpleName() + " " + RemoteMain.oneLine(t.getMessage()));
            s.release();
            return null;
        }
    }

    private void startGl() throws Throwable {
        thread = new HandlerThread("sink-gl-" + winId);
        thread.start();
        handler = new Handler(thread.getLooper());
        final Throwable[] error = new Throwable[1];
        final CountDownLatch done = new CountDownLatch(1);
        handler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    setupGl();
                } catch (Throwable t) {
                    error[0] = t;
                } finally {
                    done.countDown();
                }
            }
        });
        if (!done.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("GL 初始化超时 5s");
        if (error[0] != null) throw error[0];
        handler.postDelayed(stats, STAT_MS);
    }

    // ------------------------------------------------------------------ GL 线程上的初始化

    private void setupGl() throws Exception {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            throw new IllegalStateException("eglGetDisplay=EglNoDisplay");
        }
        int[] version = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            eglDisplay = EGL14.EGL_NO_DISPLAY;
            throw new IllegalStateException("eglInitialize 失败");
        }
        EGLConfig config = chooseConfig(true);
        if (config == null) config = chooseConfig(false);
        if (config == null) throw new IllegalStateException("eglChooseConfig 无可用配置");

        int[] ctxAttrs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, ctxAttrs, 0);
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            throw new IllegalStateException("eglCreateContext 失败 err=0x"
                    + Integer.toHexString(EGL14.eglGetError()));
        }
        int[] surfAttrs = {EGL14.EGL_NONE};
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, codecSurface, surfAttrs, 0);
        if (eglSurface == EGL14.EGL_NO_SURFACE) {
            throw new IllegalStateException("eglCreateWindowSurface 失败（编码器输入面不接受 EGL）err=0x"
                    + Integer.toHexString(EGL14.eglGetError()));
        }
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            throw new IllegalStateException("eglMakeCurrent 失败 err=0x"
                    + Integer.toHexString(EGL14.eglGetError()));
        }

        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        textureId = tex[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        program = GLES20.glCreateProgram();
        int vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER);
        int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER);
        GLES20.glAttachShader(program, vs);
        GLES20.glAttachShader(program, fs);
        // 绑定固定的 attribute 位置：渲染循环里就按字面量 0/1 提交顶点，不依赖驱动分配到的槽位
        GLES20.glBindAttribLocation(program, 0, "aPos");
        GLES20.glBindAttribLocation(program, 1, "aTex");
        GLES20.glLinkProgram(program);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
        if (linked[0] == 0) {
            String log = GLES20.glGetProgramInfoLog(program);
            throw new IllegalStateException("program link 失败 " + log);
        }
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix");

        surfaceTexture = new SurfaceTexture(textureId);
        // 上游（VD）产出就是 w x h；这里设默认缓冲尺寸，避免 SurfaceTexture 用 1x1 去接
        surfaceTexture.setDefaultBufferSize(w, h);
        surface = new Surface(surfaceTexture);
        surfaceTexture.setOnFrameAvailableListener(frameListener, handler);

        GLES20.glUseProgram(program);
        int sTex = GLES20.glGetUniformLocation(program, "sTex");
        GLES20.glUniform1i(sTex, 0);
    }

    private EGLConfig chooseConfig(boolean recordable) {
        int[] attrs = recordable
                ? new int[]{
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE}
                : new int[]{
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_NONE};
        EGLConfig[] configs = new EGLConfig[1];
        int[] num = new int[1];
        if (!EGL14.eglChooseConfig(eglDisplay, attrs, 0, configs, 0, 1, num, 0) || num[0] == 0) {
            return null;
        }
        return configs[0];
    }

    private int compileShader(int type, String src) {
        int sh = GLES20.glCreateShader(type);
        GLES20.glShaderSource(sh, src);
        GLES20.glCompileShader(sh);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            String log = GLES20.glGetShaderInfoLog(sh);
            GLES20.glDeleteShader(sh);
            throw new IllegalStateException("shader 编译失败 " + log);
        }
        return sh;
    }

    // ------------------------------------------------------------------ 渲染

    private final SurfaceTexture.OnFrameAvailableListener frameListener =
            new SurfaceTexture.OnFrameAvailableListener() {
                @Override
                public void onFrameAvailable(SurfaceTexture st) {
                    if (released) return;
                    // 合并：队列里最多一个待渲染任务 → 上游再快也只是丢中间帧，不会堆任务
                    if (renderPending.compareAndSet(false, true)) handler.post(renderTask);
                }
            };

    private final Runnable renderTask = new Runnable() {
        @Override
        public void run() {
            renderPending.set(false);
            renderFrame();
        }
    };

    private void renderFrame() {
        if (released) return;
        SurfaceTexture st = surfaceTexture;
        if (st == null || eglSurface == EGL14.EGL_NO_SURFACE) return;
        try {
            st.updateTexImage();
            st.getTransformMatrix(texMatrix);
            GLES20.glViewport(0, 0, encW, encH);
            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            GLES20.glUseProgram(program);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
            GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0);
            GLES20.glEnableVertexAttribArray(0);
            GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, POS_BUFFER);
            GLES20.glEnableVertexAttribArray(1);
            GLES20.glVertexAttribPointer(1, 2, GLES20.GL_FLOAT, false, 0, TEX_BUFFER);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(0);
            GLES20.glDisableVertexAttribArray(1);
            // pts 用源帧的时间戳：编码器吐出的 pts 才有意义（宿主本轮的 pts 另算，不影响）
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, st.getTimestamp());
            if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
                swapErrors++;
                if (swapErrors <= 3) {
                    Log.w(TAG, "remote sink=gl swapBuffers 失败 win=" + winId
                            + " err=0x" + Integer.toHexString(EGL14.eglGetError()));
                }
                return;
            }
            frames++;
            if (frames == 1) {
                firstFrameAtMs = SystemClock.uptimeMillis();
                Log.i(TAG, "remote sink=gl first_frame_ms=" + firstMs()
                        + " w=" + w + " h=" + h + " enc=" + encW + "x" + encH + " win=" + winId);
            }
        } catch (Throwable t) {
            // 换编码器/释放时 buffer 队列先失效：这是预期路径，别把 GL 线程打崩
            if (!released) {
                Log.w(TAG, "remote sink=gl 渲染异常 win=" + winId
                        + " err=" + t.getClass().getSimpleName() + " " + RemoteMain.oneLine(t.getMessage()));
            }
        }
    }

    private static FloatBuffer floatBuffer(float[] data) {
        FloatBuffer b = ByteBuffer.allocateDirect(data.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        b.put(data).position(0);
        return b;
    }

    private final Runnable stats = new Runnable() {
        @Override
        public void run() {
            if (released) return;
            statRounds++;
            long now = SystemClock.uptimeMillis();
            long dt = Math.max(1L, now - lastStatAtMs);
            long df = frames - lastStatFrames;
            lastStatAtMs = now;
            lastStatFrames = frames;
            Log.i(TAG, "remote sink=gl frames=" + frames + " fps≈" + (df * 1000L / dt)
                    + " w=" + w + " h=" + h + " enc=" + encW + "x" + encH
                    + " swap_err=" + swapErrors + " win=" + winId);
            if (statRounds < MAX_STAT_ROUNDS) handler.postDelayed(this, STAT_MS);
        }
    };

    // ------------------------------------------------------------------ 释放

    @Override
    Surface surface() {
        return surface;
    }

    @Override
    void release() {
        if (released) return;
        released = true;
        Handler h = handler;
        if (h != null) {
            h.removeCallbacks(stats);
            final CountDownLatch done = new CountDownLatch(1);
            h.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        teardownGl();
                    } catch (Throwable ignore) {
                        // 释放阶段任何异常都不该影响控制面（最多泄漏一个 EGL 上下文）
                    } finally {
                        done.countDown();
                    }
                }
            });
            try {
                done.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        } else {
            teardownGl();
        }
        if (thread != null) {
            thread.quitSafely();
            thread = null;
        }
    }

    /** 只在 GL 线程上调用：EGL 资源必须和它的上下文同线程销毁。 */
    private void teardownGl() {
        Surface s = surface;
        surface = null;
        if (s != null) {
            try {
                s.release();
            } catch (Throwable ignore) {
            }
        }
        SurfaceTexture st = surfaceTexture;
        surfaceTexture = null;
        if (st != null) {
            try {
                st.setOnFrameAvailableListener(null);
            } catch (Throwable ignore) {
            }
            try {
                st.release();
            } catch (Throwable ignore) {
            }
        }
        // 纹理/program 必须在 eglTerminate 之前删（之后就没有当前上下文了）
        if (textureId != 0) {
            try {
                GLES20.glDeleteTextures(1, new int[]{textureId}, 0);
            } catch (Throwable ignore) {
            }
            textureId = 0;
        }
        if (program != 0) {
            try {
                GLES20.glDeleteProgram(program);
            } catch (Throwable ignore) {
            }
            program = 0;
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            try {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            } catch (Throwable ignore) {
            }
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, eglSurface);
                eglSurface = EGL14.EGL_NO_SURFACE;
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext);
                eglContext = EGL14.EGL_NO_CONTEXT;
            }
            EGL14.eglTerminate(eglDisplay);
            eglDisplay = EGL14.EGL_NO_DISPLAY;
        }
    }
}
