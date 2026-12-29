-keepattributes *Annotation*,RuntimeVisibleAnnotations,AnnotationDefault
-keepclassmembers class * { @android.webkit.JavascriptInterface <methods>; }
-keep class com.x7.music.yt.potoken.** { *; }
-keep class com.vivimusic.tubex.** { *; }
-keep class com.music.innertube.** { *; }
-keep class org.schabi.newpipe.extractor.services.youtube.protos.** { *; }
-keep class org.schabi.newpipe.extractor.timeago.patterns.** { *; }
-dontwarn javax.script.**
-dontwarn java.beans.**
-dontwarn com.google.re2j.**
-dontwarn org.slf4j.impl.StaticLoggerBinder
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
