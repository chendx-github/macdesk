package com.macwin.app;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;

/**
 * 用一次性的 EGL/GL 上下文查询 GPU 信息。
 * 后续接入硬解时，这里正是 MediaCodec 输出 Surface + OES 外部纹理的渲染路径起点。
 */
final class GlInfo {

    private static String cached;

    static synchronized String renderer() {
        if (cached != null) return cached;
        cached = "GPU";
        EGLDisplay display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (display == EGL14.EGL_NO_DISPLAY) return cached;

        int[] version = new int[2];
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) return cached;

        int[] configAttrs = {
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] num = new int[1];
        if (!EGL14.eglChooseConfig(display, configAttrs, 0, configs, 0, 1, num, 0) || num[0] == 0) {
            EGL14.eglTerminate(display);
            return cached;
        }

        int[] ctxAttrs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        EGLContext ctx = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttrs, 0);
        int[] surfAttrs = {EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE};
        EGLSurface surface = EGL14.eglCreatePbufferSurface(display, configs[0], surfAttrs, 0);

        if (ctx != EGL14.EGL_NO_CONTEXT && surface != EGL14.EGL_NO_SURFACE
                && EGL14.eglMakeCurrent(display, surface, surface, ctx)) {
            String r = GLES20.glGetString(GLES20.GL_RENDERER);
            if (r != null) cached = r;
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        }

        if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface);
        if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, ctx);
        EGL14.eglTerminate(display);
        return cached;
    }
}
