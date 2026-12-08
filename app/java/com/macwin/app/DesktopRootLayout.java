package com.macwin.app;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import java.util.ArrayList;
import java.util.List;

/**
 * 桌面分层容器：**child 顺序就是 z-order**（唯一排序权威，不用 translationZ）。
 *
 * <pre>
 * [0]      DesktopView           控制器：触摸/键盘/指针捕获入口；分层模式下不画任何东西
 * [1]      DesktopBackgroundView 壁纸 + 桌面图标            ← L0
 * [2..n]   WindowLayer × N       顺序 = windows 列表顺序，index 大者在上   ← L1
 * [k]      SurfaceView(s)        VideoPlayer 的画面（由 addView 覆写插在 Overlay 之前）
 * [last]   DesktopOverlay        任务栏/菜单/托盘/控制台/拖拽磁贴/诊断/空桌面提示/hint  ← L2
 * </pre>
 *
 * 子层一律不消费触摸（不 setClickable / 不覆写 onTouchEvent），事件自然落到
 * DesktopView；它也保持全屏 (0,0)，所以 {@code onTouchEvent} 的坐标语义不变。
 */
class DesktopRootLayout extends FrameLayout {

    private final DesktopView controller;
    private final DesktopBackgroundView background;
    private final DesktopOverlay overlay;

    /** 与 controller.windows() 同序的窗口层（View 树里的实际顺序由 applyStructure 保证） */
    private final List<WindowLayer> layers = new ArrayList<>();

    private boolean structurePending;

    private final Runnable structureUpdate = new Runnable() {
        @Override
        public void run() {
            structurePending = false;
            applyStructure();
        }
    };

    DesktopRootLayout(Context c, DesktopView controller) {
        super(c);
        this.controller = controller;
        this.background = controller.backgroundView();
        this.overlay = controller.overlayView();
        super.addView(controller, match());
        super.addView(background, match());
        super.addView(overlay, match());
        controller.attachRootLayout(this);
    }

    private static LayoutParams match() {
        return new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);
    }

    /**
     * 顶层临时层（截图选区 / 截图预览）：必须压在 Overlay（任务栏、开始菜单、面板）**之上**，
     * 所以绕开上面 addView 的「插到 Overlay 之前」规则，直接追加到末尾。
     */
    void addTopLayer(View v, FrameLayout.LayoutParams lp) {
        if (lp == null) lp = match();
        super.addView(v, getChildCount(), lp);
    }

    void removeTopLayer(View v) {
        if (v != null && v.getParent() == this) removeView(v);
    }

    DesktopBackgroundView background() { return background; }

    DesktopOverlay overlay() { return overlay; }

    List<WindowLayer> layers() { return layers; }

    /**
     * 除桌面自身三层以外的子 View（VideoPlayer 的 SurfaceView）一律插到 Overlay 之前，
     * 保证任务栏/控制台/磁贴/诊断等顶层绘制压在画面之上。
     */
    @Override
    public void addView(View child, int index, ViewGroup.LayoutParams params) {
        if (child == controller || child == background || child == overlay
                || child instanceof WindowLayer) {
            super.addView(child, index, params);
            return;
        }
        int oi = indexOfChild(overlay);
        super.addView(child, oi < 0 || index < 0 ? (oi < 0 ? index : oi) : Math.min(index, oi), params);
    }

    /** 分层渲染开关：关掉时把三层全设为 GONE，交给 DesktopView 的旧路径画同一张 canvas。 */
    void setLayered(boolean layered) {
        background.setVisibility(layered ? VISIBLE : GONE);
        overlay.setVisibility(layered ? VISIBLE : GONE);
        if (!layered) {
            removeCallbacks(structureUpdate);
            structurePending = false;
            layers.clear();
            for (int i = getChildCount() - 1; i >= 0; i--) {
                if (getChildAt(i) instanceof WindowLayer) removeViewAt(i);
            }
        }
    }

    /**
     * 每帧由 DesktopView 调用：绑定窗口层并与 windows 列表对齐。
     *
     * 加/删/重排 View 会 requestLayout，在绘制过程中改 child 列表会让同帧的遍历错位，
     * 所以结构变更推迟到下一次遍历之前（postOnAnimation）执行——只慢一帧，且
     * 新窗口在 open=0 时本来也不可见。
     */
    void syncWindows(List<MacWindow> windows) {
        boolean changed = false;
        for (int i = layers.size() - 1; i >= 0; i--) {
            if (!windows.contains(layers.get(i).window())) {
                layers.remove(i);
                changed = true;
            }
        }
        for (MacWindow w : windows) {
            if (layerIndex(w) < 0) {
                layers.add(new WindowLayer(getContext(), controller, w));
                changed = true;
            }
        }
        if (!sameOrder(windows)) {
            sortLayers(windows);
            changed = true;
        }
        if (changed) scheduleStructureUpdate();
    }

    /** layers 顺序 = windows 顺序（z-order 的唯一依据），视图树由 applyStructure 跟随。 */
    private void sortLayers(List<MacWindow> windows) {
        List<WindowLayer> ordered = new ArrayList<>(windows.size());
        for (MacWindow w : windows) {
            int i = layerIndex(w);
            if (i >= 0) ordered.add(layers.get(i));
        }
        layers.clear();
        layers.addAll(ordered);
    }

    private int layerIndex(MacWindow w) {
        for (int i = 0; i < layers.size(); i++) {
            if (layers.get(i).window() == w) return i;
        }
        return -1;
    }

    private boolean sameOrder(List<MacWindow> windows) {
        if (layers.size() != windows.size()) return false;
        for (int i = 0; i < layers.size(); i++) {
            if (layers.get(i).window() != windows.get(i)) return false;
        }
        return true;
    }

    private void scheduleStructureUpdate() {
        if (structurePending) return;
        structurePending = true;
        postOnAnimation(structureUpdate);
    }

    private void applyStructure() {
        for (int i = getChildCount() - 1; i >= 0; i--) {
            View child = getChildAt(i);
            if (child instanceof WindowLayer && layerIndex(((WindowLayer) child).window()) < 0) {
                // 真移除（窗口已关）：这里允许触发 TextureView 的销毁回调
                removeViewAt(i);
            }
        }
        int at = indexOfChild(background) + 1;
        for (WindowLayer layer : layers) {
            int cur = indexOfChild(layer);
            if (cur != at) {
                // ★ 2026-11-22：换焦点会重排 z-order。旧写法 removeViewAt + addView 会把
                // TextureView 从窗口摘下 → onSurfaceTextureDestroyed → 释放 guestSurface →
                // 重新 add 时新建 SurfaceTexture + 重新 setSurface → **必然黑一帧**（用户看到“闪一下”）。
                // 改用 detach/attach：只动 mChildren 顺序，不触发 attach/detach 生命周期，
                // SurfaceTexture 和 RenderNode 都保留（和 ListView 回收子 View 同一机制）。
                if (cur >= 0) {
                    detachViewFromParent(layer);
                    attachViewToParent(layer, at, layoutParamsOf(layer));
                } else {
                    addView(layer, at, match());
                }
            }
            at++;
        }
        requestLayout();
        invalidate();
    }

    private ViewGroup.LayoutParams layoutParamsOf(View v) {
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        return lp != null ? lp : match();
    }
}