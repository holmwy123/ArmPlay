# ArmPlay release build: keep what the wireless-debugging helper loads by name
# Discord: the native bridge calls DiscordPresence's on* methods by name
-keep class com.armplay.DiscordPresence { *; }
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

# built-in emulators: LibretroDroid's native code calls back into these by name
-keep class com.swordfish.libretrodroid.** { *; }
-dontwarn com.swordfish.libretrodroid.**
