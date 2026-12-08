package com.macwin.app;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;

/**
 * 虚拟屏上的 **task root**：只负责在该屏内部启动目标 App。
 *
 * 为什么必须存在：很多 App 的 launcher activity 会在内部再 startActivity 到真正的界面
 * （例如 documentsui: LauncherActivity → FilesActivity）。这种**内部跳转不会再带 display id**，
 * 于是会落到主屏 —— 也就是"点在窗口里的 App 突然全屏跑到手机上"。
 * 只要发起方 activity 本身在虚拟屏上，子 activity 就继承这块屏。
 */
public class GuestHost extends Activity {

    private static final String TAG = "MacDesk";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent in = getIntent();
        String pkg = in == null ? null : in.getStringExtra("pkg");
        String act = in == null ? null : in.getStringExtra("act");
        if (pkg == null || act == null) {
            Log.w(TAG, "GuestHost 缺少 pkg/act，直接结束");
            finish();
            return;
        }
        try {
            Intent target = new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setComponent(new ComponentName(pkg, act));
            startActivity(target);        // 同屏、同任务：子 activity 继承本屏
            Log.i(TAG, "GuestHost 在 display " + getDisplay().getDisplayId()
                    + " 内启动 " + pkg + "/" + act);
        } catch (Throwable t) {
            Log.w(TAG, "GuestHost 启动失败 " + pkg + "/" + act, t);
            finish();
        }
    }
}
