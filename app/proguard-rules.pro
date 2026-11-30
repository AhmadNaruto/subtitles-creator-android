-keep class com.subtitlecreator.jni.** { *; }
-keepclasseswithmembernames class * { native <methods>; }
-keep class com.arthenica.ffmpegkit.** { *; }
-keep class com.arthenica.smartexception.** { *; }

# Media3 Transformer pulls classes reflectively via MediaCodec selector.
-keep class androidx.media3.** { *; }
-keepclassmembers class androidx.media3.** { *; }

# kotlinx.serialization — keep @Serializable data classes + generated serializers.
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod
-keep,includedescriptorclasses class com.subtitlecreator.**$$serializer { *; }
-keepclassmembers class com.subtitlecreator.** {
    *** Companion;
}
-keepclasseswithmembers class com.subtitlecreator.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# WhisperLib.ProgressCallback is invoked via JNI from native code.
-keep interface com.subtitlecreator.jni.WhisperLib$ProgressCallback { *; }
-keep class * implements com.subtitlecreator.jni.WhisperLib$ProgressCallback { *; }

# Strip verbose/debug log calls in release while preserving info/warn/error logs.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
