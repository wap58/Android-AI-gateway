package com.tencent.qimei.uin;

/**
 * QIMEI SDK 在 JNI_OnLoad 里可能按类名查找的占位类。
 *
 * <p>SDK 内部引用了这个类名，但公开仓库只用到了 {@code codez.jni.X} 的出票入口。
 * 留着这个空类，避免 FindClass 失败导致整个库加载失败。
 */
public final class U {

    private U() {
    }
}
