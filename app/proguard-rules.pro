# Kotlinx Serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class io.github.kasuganobot.stream.**$$serializer { *; }
-keepclassmembers class io.github.kasuganobot.stream.** { *** Companion; }
-keepclasseswithmembers class io.github.kasuganobot.stream.** { kotlinx.serialization.KSerializer serializer(...); }

# OkHttp & Brotli & ZXing
-dontwarn okhttp3.**
-dontwarn okio.**
-keep class org.brotli.dec.** { *; }
-dontwarn com.google.zxing.**

# Media3 ExoPlayer targeted reflection safety (complements Media3 consumer proguard.txt while allowing R8 to shrink unused extractors/renderers)
-keepclasseswithmembers class androidx.media3.datasource.okhttp.OkHttpDataSource$Factory {
    <init>(okhttp3.Call$Factory);
}
-keepclasseswithmembers class androidx.media3.exoplayer.hls.HlsMediaSource$Factory {
    <init>(androidx.media3.datasource.DataSource$Factory);
}
-keepclasseswithmembers class androidx.media3.extractor.flv.FlvExtractor {
    <init>();
}
-keepnames class androidx.media3.exoplayer.ExoPlayer
-keepnames class androidx.media3.session.MediaSession
-keep class androidx.media3.session.MediaStyleNotificationHelper$** { *; }
-dontwarn androidx.media3.**

# Keep WebView @JavascriptInterface callbacks in isolated :login components
-keepattributes JavascriptInterface
-keepclassmembers class io.github.kasuganobot.stream.ui.webview.** {
    @android.webkit.JavascriptInterface <methods>;
}
