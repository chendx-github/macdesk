package com.macwin.app;

/** shell 侧 GuestUserService → App 的事件回调（控制面用，不含帧）。 */
interface IGuestCallback {
    void onDisplayCreated(int id, int displayId);
    void onError(int id, String message);
    /**
     * 全局热键命中（服务端直接旁听 evdev，与窗口焦点无关）。
     * name 用于区分动作，当前只有 "screenshot"（Ctrl+Alt+Q）。
     */
    void onGlobalHotkey(String name);
}
