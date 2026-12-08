package android.view;

/**
 * 编译期桩（同上）：真实的 {@code android.view.InputEventReceiver} 是 @hide。
 *
 * 运行时由 boot classpath 上的实现接管，所以这里的方法体不会被执行。
 * 签名必须和真实实现一致：<init>(InputChannel, Looper)、
 * onInputEvent(InputEvent)、finishInputEvent(InputEvent, boolean)。
 */
public abstract class InputEventReceiver {
    protected InputEventReceiver(InputChannel inputChannel, android.os.Looper looper) {
        throw new RuntimeException("stub");
    }

    public void onInputEvent(InputEvent event) {
        throw new RuntimeException("stub");
    }

    public final void finishInputEvent(InputEvent event, boolean handled) {
        throw new RuntimeException("stub");
    }
}
