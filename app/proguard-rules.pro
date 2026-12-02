# ArmPlay release build: keep what the wireless-debugging helper loads by name
-keep class io.github.muntashirakon.** { *; }
-dontwarn io.github.muntashirakon.**
-keep class org.conscrypt.** { *; }
-dontwarn org.conscrypt.**
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**
-dontwarn com.android.org.conscrypt.**
-dontwarn org.apache.harmony.xnet.provider.jsse.**
-dontwarn javax.annotation.**
# started by name through the helper (app_process) for per-app volume
-keep class com.armplay.ShellMain { *; }
