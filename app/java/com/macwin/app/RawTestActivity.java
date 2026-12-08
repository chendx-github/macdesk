package com.macwin.app;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 极简输入测试：普通 View + 标准 Button，无沉浸模式、无自绘桌面、无任何自定义处理。
 * 如果鼠标在这里也不灵 → 问题在 Activity/窗口/ROM 层；如果正常 → 问题在 DesktopView。
 */
public class RawTestActivity extends Activity {

    private TextView info;
    private int clicks, hovers, downs;
    private float hx, hy;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout ll = new LinearLayout(this);
        ll.setOrientation(LinearLayout.VERTICAL);
        ll.setBackgroundColor(Color.WHITE);
        ll.setPadding(40, 40, 40, 40);

        info = new TextView(this);
        info.setTextColor(Color.BLACK);
        info.setTextSize(16);
        info.setText("极简输入测试（无自定义处理）\n\n点下面的按钮试试");
        ll.addView(info);

        Button btn = new Button(this);
        btn.setText("标准按钮");
        btn.setOnClickListener(v -> {
            clicks++;
            update("onClick 触发 #" + clicks);
        });
        ll.addView(btn);

        View pad = new View(this);
        pad.setBackgroundColor(Color.rgb(230, 230, 235));
        pad.setOnGenericMotionListener(new View.OnGenericMotionListener() {
            @Override
            public boolean onGenericMotion(View v, MotionEvent e) {
                hovers++;
                hx = e.getX();
                hy = e.getY();
                update(null);
                return false;
            }
        });
        pad.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    downs++;
                    update(null);
                }
                return true;
            }
        });
        ll.addView(pad, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 600));
        setContentView(ll);
    }

    private void update(String extra) {
        String s = "极简输入测试（无自定义处理）\n\n"
                + "标准按钮 onClick: " + clicks + "\n"
                + "触摸 DOWN: " + downs + "\n"
                + "generic 事件: " + hovers + "\n"
                + "悬停坐标: " + (int) hx + ", " + (int) hy + "\n"
                + "窗口焦点: " + (hasWindowFocus() ? "有" : "无") + "\n"
                + (extra == null ? "" : extra + "\n");
        info.setText(s);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        update(null);
    }
}
