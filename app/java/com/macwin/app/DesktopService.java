package com.macwin.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * 让 MacDesk 这个进程**别在后台被内存杀手干掉**的前台服务。
 *
 * <h3>为什么需要</h3>
 * 真机取证（`dumpsys activity exit-info com.macwin.app`，2026-11-26）：
 * <pre>
 *   #1 23:01:35 reason=2 (SIGNALED) status=9 importance=400 pss=89MB   ← 400 = CACHED（后台）
 *   #0 23:01:58 reason=2 (SIGNALED) status=9 importance=400 pss=0.00
 * </pre>
 * `importance=400(IMPORTANCE_CACHED)` 说明进程当时在**后台**，被直接 SIGKILL（不是 ANR、不是 Java
 * 崩溃，crash buffer 是空的）。手机本身内存紧张（同时段 umms 正在杀安全中心/录音机），
 * 所以"用着用着 MacDesk 没了"就是这个原因 —— 一块桌面 + N 个虚拟屏的宿主，不该是"缓存进程"。
 *
 * <p>开前台服务后进程 importance 从 cached(400) 抬到前台服务档位（125/200），被杀的概率
 * 大幅下降；代价是状态栏常驻一条低优先级通知（用户可见即可接受，这也符合"桌面常驻"的语义）。
 */
public class DesktopService extends Service {

    private static final String TAG = "MacDesk";
    private static final String CHANNEL = "macdesk-desktop";
    private static final int NOTIF_ID = 1001;

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            NotificationManager nm =
                    (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "桌面运行中",
                        NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                ch.setSound(null, null);
                ch.enableVibration(false);
                nm.createNotificationChannel(ch);
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(this, CHANNEL)
                    : new Notification.Builder(this);
            Notification n = b.setContentTitle("MacDesk")
                    .setContentText("桌面正在托管 App 窗口（关掉这个通知会结束桌面）")
                    .setSmallIcon(android.R.drawable.ic_menu_view)
                    .setOngoing(true)
                    .build();
            if (Build.VERSION.SDK_INT >= 34) {
                // targetSdk 34+ 必须显式给类型，且要和 manifest 的 foregroundServiceType 一致
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIF_ID, n);
            }
            Log.i(TAG, "前台服务已启动（进程 importance 抬到前台服务档，别让后台杀手干掉）");
        } catch (Throwable t) {
            // 起不来也不能崩：那会把"防被杀"变成"自己崩"
            Log.w(TAG, "前台服务启动失败（继续以普通进程运行）", t);
            stopSelf();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 被系统杀掉后尽量重启：桌面的窗口能从会话恢复，但进程活着更省事
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /** 供 Activity 调用：确保服务在跑（重复调用无副作用）。 */
    static void ensure(Context ctx) {
        try {
            Intent i = new Intent(ctx, DesktopService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Throwable t) {
            Log.w("MacDesk", "启动前台服务失败", t);
        }
    }

    static void stop(Context ctx) {
        try {
            ctx.stopService(new Intent(ctx, DesktopService.class));
        } catch (Throwable ignore) {
        }
    }
}
