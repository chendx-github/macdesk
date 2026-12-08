package com.macwin.app;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

/**
 * 测试用「独占输入」的 App：抢鼠标捕获 + 吞掉所有按键，
 * 用来验证 MacDesk 的注入通路是否真把事件送到 guest，以及桌面能不能把输入抢回来。
 *
 * 启动方式（由 MacDesk 的 shell 侧服务放到虚拟屏上）：
 *   am start --display <id> -n com.macwin.app/.GrabTestActivity
 */
public class GrabTestActivity extends Activity implements View.OnCapturedPointerListener {

    private static final String TAG = "GrabTest";
    private TextView label;
    private android.widget.EditText edit;
    private int moves, downs, scrolls, keys, grabbed;
    private float lastX, lastY;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        label = new TextView(this);
        label.setBackgroundColor(Color.WHITE);
        label.setTextColor(Color.BLACK);
        label.setTextSize(18);
        label.setPadding(40, 60, 40, 40);
        label.setText(render());
        View root = label;
        root.setFocusable(true);
        root.setFocusableInTouchMode(true);
        root.setOnCapturedPointerListener(this);
        root.setOnGenericMotionListener(new View.OnGenericMotionListener() {
            @Override
            public boolean onGenericMotion(View v, MotionEvent e) {
                if (e.getSource() == android.view.InputDevice.SOURCE_MOUSE) {
                    moves++;
                    Log.i(TAG, "mouse move display=" + getDisplay().getDisplayId() + " moves=" + moves + " act=" + e.getActionMasked());
                    lastX = e.getX();
                    lastY = e.getY();
                    float vs = e.getAxisValue(MotionEvent.AXIS_VSCROLL);
                    if (e.getAction() == MotionEvent.ACTION_SCROLL || vs != 0f) scrolls++;
                    label.setText(render());
                    return true;      // 独占：吞掉
                }
                return false;
            }
        });
        root.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    downs++;
                    Log.i(TAG, "touch down display=" + getDisplay().getDisplayId() + " downs=" + downs);
                    // 抢夺鼠标：之后就收到相对位移
                    v.requestPointerCapture();
                    grabbed++;
                }
                label.setText(render());
                return true;
            }
        });
        // 文本输入测试区（验证中文经剪贴板 + Ctrl+V 进入 guest）
        edit = new android.widget.EditText(this);
        edit.setHint("点这里，然后用 MacDesk 控制台的「输入文本」发送中文");
        edit.setTextSize(16);
        edit.setSingleLine(true);
        android.widget.LinearLayout ll = new android.widget.LinearLayout(this);
        ll.setOrientation(android.widget.LinearLayout.VERTICAL);
        ll.setBackgroundColor(Color.WHITE);
        ll.addView(root, new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 3f));
        ll.addView(edit, new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        edit.setFocusable(true);
        edit.setFocusableInTouchMode(true);
        edit.post(new Runnable() {
            @Override
            public void run() {
                edit.requestFocus();       // 启动就聚焦输入框，测试粘贴
            }
        });
        edit.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                Log.i(TAG, "edit focus=" + hasFocus);
            }
        });
        edit.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
                Log.i(TAG, "edit text=" + s);
            }

            @Override
            public void afterTextChanged(android.text.Editable s) {
            }
        });
        setContentView(ll);
        root = ll;
        root.requestFocus();
        Log.i(TAG, "GrabTestActivity onCreate display=" + getDisplay().getDisplayId());
    }

    @Override
    public boolean onCapturedPointer(View v, MotionEvent e) {
        moves++;
        lastX = e.getX();
        lastY = e.getY();
        if (e.getAction() == MotionEvent.ACTION_SCROLL) scrolls++;
        if ((e.getButtonState() & MotionEvent.BUTTON_PRIMARY) != 0) downs++;
        label.setText(render());
        return true;
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        Log.i(TAG, "windowFocus=" + hasFocus);
        if (hasFocus && edit != null) {
            edit.requestFocus();
            Log.i(TAG, "edit requestFocus -> hasFocus=" + edit.hasFocus());
        }
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        keys++;
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    getSystemService(CLIPBOARD_SERVICE);
            CharSequence clip = cm.getPrimaryClip() != null
                    && cm.getPrimaryClip().getItemCount() > 0
                    ? cm.getPrimaryClip().getItemAt(0).getText() : null;
            Log.i(TAG, "clipboard=" + clip);
        } catch (Throwable t) {
            Log.w(TAG, "读剪贴板失败", t);
        }
        Log.i(TAG, "key down " + code + " editFocus=" + (edit != null && edit.hasFocus())
                + " keys=" + keys);
        label.setText(render());
        return true;              // 吞掉
    }

    @Override
    public boolean onKeyUp(int code, KeyEvent e) {
        return true;
    }

    private String render() {
        return "GrabTest（独占输入测试）\n\n"
                + "display      " + getDisplay().getDisplayId() + "\n"
                + "鼠标移动     " + moves + "\n"
                + "鼠标按键     " + downs + "\n"
                + "滚轮         " + scrolls + "\n"
                + "按键         " + keys + "\n"
                + "捕获请求     " + grabbed + "\n\n"
                + "最后坐标     " + (int) lastX + ", " + (int) lastY + "\n\n"
                + "所有按键都被本页吞掉。\n"
                + "回到 MacDesk 桌面：按两次 Esc。";
    }
}
