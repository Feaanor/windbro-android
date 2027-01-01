-keepattributes *Annotation*
-keep class com.windbro.android.core.** { *; }
-dontwarn java.lang.invoke.**

# sing-box libbox (gomobile bindings + JNI)
-keep class io.nekohasekai.libbox.** { *; }
-keep class go.** { *; }
-keep class com.windbro.android.vpn.** { *; }
-dontwarn go.**
-dontwarn io.nekohasekai.libbox.**
