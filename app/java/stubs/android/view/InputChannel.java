package android.view;

/**
 * 编译期桩：真正的 {@code android.view.InputChannel} 是 @hide，不在 SDK 的
 * android.jar 里。运行时 ART 优先从 boot classpath 解析，本类的定义会被忽略，
 * 只用来让 javac 通过（子类构造器的参数类型必须与真实签名一致）。
 */
public final class InputChannel {
}
