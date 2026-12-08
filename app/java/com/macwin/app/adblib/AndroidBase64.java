package com.macwin.app.adblib;

import android.util.Base64;

/**
 * AdbLib 需要的 base64 实现（Android 侧）。
 *
 * <p>上游把 base64 抽成 {@link AdbBase64} 接口，是为了同一份协议代码能跑在 JVM 上；
 * Android 自带 {@link android.util.Base64}，这里直接转调（NO_WRAP：ADB 的公钥载荷不能带换行）。
 */
public final class AndroidBase64 implements AdbBase64 {

    @Override
    public String encodeToString(byte[] data) {
        return Base64.encodeToString(data, Base64.NO_WRAP);
    }
}
