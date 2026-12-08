package com.macwin.app;

import android.graphics.Canvas;
import android.graphics.RectF;

/**
 * 一块虚拟屏的取景器（两种后端：shell 侧可信屏 / 应用内非可信屏）。
 *
 * <p>public 是跨包实现的必要声明：远端后端 {@code com.macwin.app.remote.RemoteSession} 在另一个包里
 * 实现同一个接缝（R5）。接口方法本来就隐式 public，所以这只是可见性，没有语义变化。
 */
public interface Mirror {
    void start(int w, int h, int dpi, boolean publicDisplay);

    void setSize(int w, int h);

    void setDpi(int dpi);

    boolean hasFrame();

    void drawInto(Canvas c, RectF slot);

    String describe();

    void release();
}
