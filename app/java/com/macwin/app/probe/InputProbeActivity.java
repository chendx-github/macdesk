package com.macwin.app.probe;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.TextView;

/**
 * 输入探针（自测用，不依赖任何第三方 App）：把自己托管到虚拟屏里，
 * **对每一次手势给出一个"这一下到底算不算一次点击/拖动"的判决**，并逐条打日志。
 *
 * <p>为什么要它：微信那种 App 无法观测内部判定，之前只能靠"top activity 有没有变"间接猜
 * （见 {@code .pi/specs/macdesk-input-loss/evidence/wechat-click-ab.sh}）。
 * 这里把判定内化：
 * <pre>
 *   IPROBE gesture #7 kind=click ok=true  x=540 y=960 moves=0 dur=62ms cancel=0 src=0x1002 tool=0 p=1.00 dev=0
 *   IPROBE gesture #8 kind=drag  ok=true  x=540 y=1400 moves=17 dx=0 dy=-880 dur=410ms cancel=0 bits=0x0
 *   IPROBE gesture #9 kind=click ok=false reason=cancel x=.. y=.. (焦点被抢/手势被打断就是这个)
 * </pre>
 *
 * <p>判定规则（刻意写得和 AOSP 那套一致，越简单越好对照）：
 * <ul>
 *   <li>click：DOWN →（位移 ≤ {@value #TAP_SLOP}px）→ UP，且**没有** ACTION_CANCEL、时长 &lt; {@value #TAP_TIMEOUT}ms；</li>
 *   <li>drag：DOWN →≥1 条 MOVE 且总位移 &gt; {@value #TAP_SLOP}px → UP；</li>
 *   <li>cancel：任何时刻收到 ACTION_CANCEL —— 这是"窗口焦点被搬走"的直接证据。</li>
 * </ul>
 *
 * <p>同时统计 {@link View#performClick()} 真正被触发的次数（View.onTouchEvent 的点击语义），
 * 和"手势判决"分开打，方便区分"事件到了" vs "被当成点击"。
 */
public class InputProbeActivity extends Activity {

    private static final String TAG = "MacDeskProbe";

    /** 点击的最大位移（px，虚拟屏坐标）。 */
    private static final float TAP_SLOP = 24f;
    /** 点击的最大时长（ms）。 */
    private static final long TAP_TIMEOUT = 600L;

    private TextView tv;

    private int downCount, upCount, moveCount, cancelCount, otherCount;
    private int clickOk, clickBad, dragOk, performClicks;
    private long lastDownAt;
    private long minGapMs = Long.MAX_VALUE;
    private final StringBuilder recent = new StringBuilder();

    // ---- 当前手势
    private boolean inGesture;
    private int gestureMoves;
    private long gestureStartAt;
    private float startX, startY, lastX = -1f, lastY = -1f;
    private int gestureIndex;
    /** DOWN 那一刻窗口有没有焦点。真 App（微信之类）没有焦点时会把这次点击直接丢掉。 */
    private boolean gestureHadFocus = true;
    private int noFocusBad;
    /** 这条手势里出现过的最大手指数 + 见过的 pointer id 集合（多指验证用）。 */
    private int gestureMaxPointers = 1;
    private final java.util.TreeSet<Integer> gestureIds = new java.util.TreeSet<>();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        tv = new TextView(this) {
            @Override
            public boolean performClick() {
                performClicks++;
                Log.i(TAG, "IPROBE performClick #" + performClicks);
                refresh();
                return super.performClick();
            }
        };
        tv.setBackgroundColor(Color.parseColor("#0B1118"));
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(16f);
        tv.setGravity(Gravity.CENTER);
        if (getIntent() != null && getIntent().getBooleanExtra("ime_test", false)) {
            // IME 归属实验：guest 里给一个输入框并主动拉起输入法，
            // 然后看输入法窗口落在哪块屏（dumpsys window displays 的 mImeWindow）。
            android.widget.EditText et = new android.widget.EditText(this);
            et.setHint("IME probe");
            et.setTextColor(Color.WHITE);
            setContentView(et);
            et.requestFocus();
            final int did = getDisplay() == null ? -1 : getDisplay().getDisplayId();
            Log.i(TAG, "IPROBE ime_test 请求输入法 display=" + did);
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override
                public void run() {
                    android.view.inputmethod.InputMethodManager imm =
                            (android.view.inputmethod.InputMethodManager)
                                    getSystemService(INPUT_METHOD_SERVICE);
                    if (imm != null && tv != null) {
                        imm.showSoftInput(et, 0);
                        Log.i(TAG, "IPROBE ime_test showSoftInput 已调用 display=" + did);
                    }
                }
            }, 1500L);
            return;
        }
        setContentView(tv);
        tv.setText("InputProbe\n等待事件…");
        Log.i(TAG, "IPROBE ready display="
                + (getDisplay() == null ? -1 : getDisplay().getDisplayId()));
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int a = e.getActionMasked();
        long now = SystemClock.uptimeMillis();
        switch (a) {
            case MotionEvent.ACTION_DOWN:
                downCount++;
                if (lastDownAt > 0) {
                    long gap = now - lastDownAt;
                    if (gap < minGapMs) minGapMs = gap;
                }
                lastDownAt = now;
                startGesture(e, now);
                break;
            case MotionEvent.ACTION_MOVE:
                moveCount++;
                if (inGesture) {
                    // ★ 关键诊断：App 侧收到的 MOVE 到底带不带 buttonState？
                    //   Flutter（RustDesk 就是）判断"按住拖动"靠的就是这个字段。
                    //   只打首帧与每 20 帧，避免刷屏。
                    if (gestureMoves == 0 || gestureMoves % 20 == 0) {
                        Log.i(TAG, "IPROBE move#" + gestureMoves
                                + " x=" + (int) e.getX() + " y=" + (int) e.getY()
                                + " btnState=0x" + Integer.toHexString(e.getButtonState())
                                + " actionBtn=0x" + Integer.toHexString(actionButtonOf(e))
                                + " src=0x" + Integer.toHexString(e.getSource())
                                + " tool=" + e.getToolType(0)
                                + " ptrs=" + e.getPointerCount()
                                + " dt=" + e.getDownTime() + " et=" + e.getEventTime());
                    }
                    gestureMoves++;
                    lastX = e.getX();
                    lastY = e.getY();
                    if (e.getPointerCount() > gestureMaxPointers) {
                        gestureMaxPointers = e.getPointerCount();
                    }
                    for (int i = 0; i < e.getPointerCount(); i++) gestureIds.add(e.getPointerId(i));
                }
                break;
            case MotionEvent.ACTION_UP:
                upCount++;
                finishGesture(e, now, false);
                break;
            case MotionEvent.ACTION_CANCEL:
                cancelCount++;
                Log.w(TAG, "IPROBE cancel #" + cancelCount);
                finishGesture(e, now, true);
                break;
            default:
                otherCount++;
                break;
        }
        refresh();
        return true;
    }

    private void startGesture(MotionEvent e, long now) {
        inGesture = true;
        gestureIndex++;
        gestureMoves = 0;
        gestureStartAt = now;
        startX = e.getX();
        startY = e.getY();
        gestureHadFocus = hasWindowFocus();
        gestureMaxPointers = e.getPointerCount();
        gestureIds.clear();
        for (int i = 0; i < e.getPointerCount(); i++) gestureIds.add(e.getPointerId(i));
        lastX = startX;
        lastY = startY;
        Log.i(TAG, "IPROBE down #" + downCount + " x=" + (int) startX + " y=" + (int) startY
                + " src=0x" + Integer.toHexString(e.getSource())
                + " tool=" + e.getToolType(0)
                + " p=" + String.format("%.2f", e.getPressure(0))
                + " dev=" + e.getDeviceId()
                + " hasFocus=" + hasWindowFocus());
    }

    private void finishGesture(MotionEvent e, long now, boolean cancelled) {
        if (!inGesture) return;
        inGesture = false;
        float x = e.getX(), y = e.getY();
        long dur = now - gestureStartAt;
        float moved = (float) Math.hypot(x - startX, y - startY);
        String kind = (gestureMoves > 0 && moved > TAP_SLOP) ? "drag" : "click";
        boolean ok;
        String reason = "-";
        if (!gestureHadFocus && !cancelled) {
            // ★ 这一条就是"点了不生效"的真身：事件到了，但窗口没焦点，真 App 会当它没发生。
            ok = false;
            reason = "nofocus";
            noFocusBad++;
        } else if (cancelled) {
            ok = false;
            reason = "cancel";
        } else if (kind.equals("click")) {
            ok = moved <= TAP_SLOP && dur < TAP_TIMEOUT;
            if (!ok) reason = moved > TAP_SLOP ? "moved" : "too_long";
        } else {
            ok = true;   // 拖动：有 MOVE 且位移超阈值，到 UP 就算完整
        }
        if (kind.equals("click")) {
            if (ok) clickOk++; else clickBad++;
        } else if (ok) {
            dragOk++;
        }
        Log.i(TAG, "IPROBE gesture #" + gestureIndex + " kind=" + kind + " ok=" + ok
                + (ok ? "" : " reason=" + reason)
                + " x=" + (int) x + " y=" + (int) y
                + " moves=" + gestureMoves
                + " dx=" + (int) (x - startX) + " dy=" + (int) (y - startY)
                + " dur=" + dur + "ms"
                + " src=0x" + Integer.toHexString(e.getSource())
                + " tool=" + e.getToolType(0)
                + " bits=0x" + Integer.toHexString(e.getButtonState())
                // ★ 关键判据：真 App（微信之类）在 **窗口没有焦点** 时会把这次点击丢掉。
                //   所以"事件到了"不等于"点击会被接受" —— 这里记的是 **按下那一刻** 的焦点状态。
                + " hasFocusDown=" + gestureHadFocus
                + " ptrs=" + gestureMaxPointers + " ids=" + gestureIds);
        if (ok && kind.equals("click")) {
            tv.performClick();     // 顺便验证 View 的点击语义真的能走通
        }
    }

    private int focusGained, focusLost;
    private int buttonPress, buttonRelease;

    /** getActionButton 是隐藏 API，反射读（验证右键/中键到底是哪一个键）。 */
    private static int actionButtonOf(MotionEvent e) {
        try {
            java.lang.reflect.Method m = MotionEvent.class.getMethod("getActionButton");
            m.setAccessible(true);
            return (Integer) m.invoke(e);
        } catch (Throwable t) {
            return -1;
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) focusGained++; else focusLost++;
        Log.i(TAG, "IPROBE windowFocus=" + hasFocus + " (gained=" + focusGained
                + " lost=" + focusLost + ")");
        refresh();
    }

    /** 鼠标 hover / 滚轮走这条通道。 */
    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent e) {
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_HOVER_MOVE || a == MotionEvent.ACTION_SCROLL
                || a == MotionEvent.ACTION_BUTTON_PRESS || a == MotionEvent.ACTION_BUTTON_RELEASE) {
            if (a == MotionEvent.ACTION_BUTTON_PRESS) buttonPress++;
            if (a == MotionEvent.ACTION_BUTTON_RELEASE) buttonRelease++;
            Log.i(TAG, "IPROBE mouse " + MotionEvent.actionToString(a)
                    + " x=" + (int) e.getX() + " y=" + (int) e.getY()
                    + " btn=0x" + Integer.toHexString(e.getButtonState())
                    + " actionBtn=0x" + Integer.toHexString(actionButtonOf(e))
                    + " vs=" + e.getAxisValue(MotionEvent.AXIS_VSCROLL));
            refresh();
            return true;
        }
        return super.dispatchGenericMotionEvent(e);
    }

    private void refresh() {
        recent.append('x');
        if (recent.length() > 120) recent.delete(0, recent.length() - 120);
        tv.setText("InputProbe\n\ndown " + downCount + "   up " + upCount
                + "\nmove " + moveCount + "   cancel " + cancelCount
                + "\nclick ok " + clickOk + "  bad " + clickBad
                + "\ndrag ok " + dragOk + "  performClick " + performClicks
                + "\nlast " + (int) lastX + "," + (int) lastY
                + "\nbuttonPress " + buttonPress + "  release " + buttonRelease
                + "\nnoFocus 丢掉 " + noFocusBad
                + "\nfocus +" + focusGained + " -" + focusLost
                + "  minGap " + (minGapMs == Long.MAX_VALUE ? "-" : minGapMs + "ms"));
    }
}