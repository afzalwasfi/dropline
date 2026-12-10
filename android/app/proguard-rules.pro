# Python (yt-dlp via Chaquopy) calls back into this interface by method name.
-keep interface com.dropline.autodj.youtube.ProgressSink { *; }
-keep class * implements com.dropline.autodj.youtube.ProgressSink { public void onProgress(double); }
-keep class com.chaquo.python.** { *; }

# WebRTC: Java classes and methods are called from native code by name. libjingle_peerconnection_so
# looks up org.jni_zero.JniZero when it loads; without it Listen Together aborts the app (JNI java_class == null).
-keep class org.webrtc.** { *; }
-keep class org.jni_zero.** { *; }
-dontwarn org.webrtc.**
-dontwarn org.jni_zero.**

# kotlinx.serialization: generated serializers of the app's @Serializable classes.
-keepattributes *Annotation*, InnerClasses
-keepclassmembers @kotlinx.serialization.Serializable class com.dropline.** {
    *** Companion;
    *** INSTANCE;
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.dropline.**$$serializer { *; }

# Lifecycle 2.8 + Compose UI 1.6: keep Compose's LocalLifecycleOwner accessor, or the minified app crashes at
# launch with "CompositionLocal LocalLifecycleOwner not present" (androidx issue 336842920).
-if public class androidx.compose.ui.platform.AndroidCompositionLocals_androidKt {
    public static *** getLocalLifecycleOwner();
}
-keep public class androidx.compose.ui.platform.AndroidCompositionLocals_androidKt {
    public static *** getLocalLifecycleOwner();
}
