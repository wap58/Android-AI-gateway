package com.tencent.qimei.codez.jni;

import android.content.Context;

/**
 * 腾讯 QIMEI SDK 的 JNI 桥接类。
 *
 * <p>类名、方法名与签名必须与 {@code libqimei.so} 里注册表完全一致（SDK 在
 * {@code JNI_OnLoad} 里用 {@code RegisterNatives} 绑定），否则加载会失败。
 *
 * <p>我们只用到 {@link #uk(String, String, String, String, String)}：按本次请求的
 * bus_info 现签一张 uskey 票据。其余方法是为了让注册表整表绑定成功而声明的占位。
 */
public final class X {

    private X() {
    }

    /** SDK 初始化（我们不调用，保留声明以匹配注册表）。 */
    public static native boolean i(Context context, String[] args, String str, int value);

    public static native int r(String str, int value);

    public static native void v();

    /**
     * 出票：{@code uk(appKey, qimei36, guid, busId, busInfo)}，顺序不能变。
     *
     * @return base64 票据（Android 版 SDK 约 332 字符）
     */
    public static native String uk(String appKey, String qimei36, String guid, String busId, String busInfo);

    public static native String lk(String str);

    public static native void ti(String str);

    public static native void nd();
}
