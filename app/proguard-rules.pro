# ONNX Runtime JNI/reflection metadata.
-keep class ai.onnxruntime.** { *; }
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
-dontwarn ai.onnxruntime.**

# FFmpegKit JNI bindings and callback classes.
-keep class com.arthenica.ffmpegkit.** { *; }
-dontwarn com.arthenica.ffmpegkit.**
-keep class com.arthenica.smartexception.** { *; }
-dontwarn com.arthenica.smartexception.**

# OkHttp/Okio optional platform integrations.
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Keep Spatial Audio JNI bridge and ViewModel constructors for R8 Release builds.
-keep class com.aistudio.mediatool.core.spatial.RealtimeSpatialBridge { *; }
-keepclassmembers class * extends androidx.lifecycle.AndroidViewModel {
    public <init>(android.app.Application);
}

-keep class com.aistudio.mediatool.core.spatial.environment.SteamAudioEnvironmentBridge {
    native <methods>;
}
