# Compose 运行时由 R8 规则自动处理；这里只保留必须反射/序列化的成员。
-keepclassmembers class dev.aigw.core.trae.** { <fields>; }
-keep class dev.aigw.core.store.** { *; }
-dontwarn org.nanohttpd.**

# Tink（androidx.security.crypto 的依赖）引用了仅编译期存在的 JSR-305 注解
-dontwarn javax.annotation.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn com.google.j2objc.annotations.**

# 腾讯 QIMEI 出票 SDK（libqimei.so）通过 JNI 按类名反射加载：
# - com.tencent.qimei.codez.jni.X 的 native 方法名要与 so 里 FindClass/GetStaticMethodID 对上
# - com.tencent.qimei.uin.U 是 so 在 JNI_OnLoad 里按类名找的占位类，被混淆/裁剪会导致整个库加载失败
-keep class com.tencent.qimei.** { *; }
-dontwarn com.tencent.qimei.**

# i996 SSH 隧道：JSch 按类名反射加载 com.jcraft.jsch.jce.* / bc.* 等实现类，
# 整包保留；JSch 还引用了可选的 slf4j / log4j / jna / bcprov（未打包，缺类不应导致 R8 报错）
-keep class com.jcraft.jsch.** { *; }
-dontwarn com.jcraft.jsch.**
-dontwarn org.slf4j.**
-dontwarn org.apache.logging.log4j.**
-dontwarn com.sun.jna.**
-dontwarn org.bouncycastle.**
-dontwarn org.newsclub.**
-dontwarn org.ietf.**
