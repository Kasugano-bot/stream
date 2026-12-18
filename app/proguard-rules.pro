# Kotlinx Serialization (relies on official bundled consumer rules; no blanket app-wide Companion keep)
-dontnote kotlinx.serialization.AnnotationsKt

# OkHttp, Brotli & ZXing
-dontwarn okhttp3.**
-dontwarn okio.**
-keep class org.brotli.dec.** { *; }
-dontwarn com.google.zxing.**

# Media3 Notification & Session compatibility (all MediaSources and Extractors are instantiated directly without reflection)
-keep class androidx.media3.session.MediaStyleNotificationHelper$** { *; }
-dontwarn androidx.media3.**
