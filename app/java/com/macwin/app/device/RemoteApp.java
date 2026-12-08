package com.macwin.app.device;

/**
 * 远端设备上的一个可启动 App（对端包清单的一行）。
 *
 * <p>三样东西都来自**目标设备**：{@code pkg/activity} 由设备侧 {@code APPS} 枚举给出，
 * {@code label} 是对端 {@code PackageManager.getApplicationLabel} 的结果（目标机 locale 的本地化名，
 * 例如 zh-CN 的「浏览器/相机/联系人」）。宿主只有本机的包表 —— 远端 App 在宿主里根本不存在，
 * 按包名截断只会得到 {@code browser/camera/contacts} 这种英文段。
 * 真图标由设备侧 <b>ICON</b> 命令逐个拉（见 {@code RemoteIcons} / {@code DeviceLink#iconPng}），
 * 拿不到由 UI 画首字色块。{@code label} 缺失（异常/老服务端）时本类构造器退回包名末段，格子里永远有字。
 */
public final class RemoteApp {

    public final String pkg;
    /** 完整 Activity 名（{@code .Settings} 这种相对名已补成 {@code pkg.Settings}）；空串 = 让设备侧解析。 */
    public final String activity;
    /** 对端 PackageManager 给的本地化名（缺失时构造器退回包名末段）。 */
    public final String label;

    public RemoteApp(String pkg, String activity, String label) {
        this.pkg = pkg;
        this.activity = activity == null ? "" : activity;
        this.label = label == null || label.isEmpty() ? shortName(pkg) : label;
    }

    /** 包名末段（{@code com.android.settings → settings}）：**只在 label 缺失时**兜底，正常路径不用它。 */
    public static String shortName(String pkg) {
        if (pkg == null || pkg.isEmpty()) return "?";
        int i = pkg.lastIndexOf('.');
        return i < 0 || i == pkg.length() - 1 ? pkg : pkg.substring(i + 1);
    }

    public String key() {
        return pkg;
    }

    @Override
    public String toString() {
        return pkg + (activity.isEmpty() ? "" : "/" + activity);
    }
}
