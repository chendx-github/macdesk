// 框架 Parcelable 的最小声明，只给 aidl 编译器认类型用（android.jar 里没有 .aidl）。
// 生成代码按 android.view.Surface.CREATOR 读写，不需要额外实现。
package android.view;

parcelable Surface;