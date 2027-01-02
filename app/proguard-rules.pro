# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# Preserve line number information for debugging stack traces
-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

# Remove logging in release builds (removes Log.d, Log.v, Log.i calls)
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int i(...);
    public static int d(...);
    public static int w(...);
}

# Keep org.json classes (though they're in Android SDK, better safe than sorry)
-keep class org.json.** { *; }

# ONNX Runtime constructs output tensors via JNI on the first prediction.
# https://onnxruntime.ai/docs/build/android.html
-keep class ai.onnxruntime.** { *; }

# Keep BuildConfig for runtime checks if needed
-keep class rocks.pkb.plektra.BuildConfig { *; }

# embedded wireless-ADB.
# libadb.so binds JNI to the hardcoded class moe/shizuku/manager/adb/PairingContext, and the
# vendored ADB stack uses reflection and crypto, so keep it all clear of R8 stripping and renaming.
-keep class moe.shizuku.manager.adb.** { *; }
-keepclasseswithmembernames class * { native <methods>; }
-keep class org.lsposed.hiddenapibypass.** { *; }

# Shizuku starts the UserService by class name in its own process.
-keep class rocks.pkb.plektra.shizuku.PrivilegedShellService { <init>(...); }
-dontwarn org.conscrypt.**
-dontwarn com.android.org.conscrypt.**
