# Keep JNI entrypoints and reflection-sensitive transport/compression classes.
-keep class com.termux.x11.** { *; }
-keep class io.github.trespssr.vagwine.usb.NativePty { *; }
-keep class io.github.trespssr.vagwine.x11.** { *; }
-keep class com.hoho.android.usbserial.** { *; }
-keep class com.github.luben.zstd.** { *; }
-dontwarn java.awt.**
