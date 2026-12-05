# UMOX R8 / ProGuard Rules

# Preserve ViewBinding classes
-keepclassmembers class * implements androidx.viewbinding.ViewBinding {
    public static ** inflate(...);
    public static ** bind(...);
}

# Preserve Application components & callbacks
-keep public class com.umox.app.** { *; }
-keepclassmembers class com.umox.app.** {
    @android.webkit.JavascriptInterface <methods>;
}

# Keep Kotlin coroutines & metadata safely
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-dontwarn kotlinx.coroutines.**

# Media3 / ExoPlayer
-keep class androidx.media3.** { *; }
-dontwarn androidx.media3.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn org.checkerframework.**
-dontwarn javax.annotation.**
