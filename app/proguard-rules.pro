# Kotlinx Serialization (relies on official bundled consumer rules; no blanket app-wide Companion keep)
-dontnote kotlinx.serialization.AnnotationsKt

# OkHttp, Brotli & ZXing
-dontwarn okhttp3.**
-dontwarn okio.**
-keep class org.brotli.dec.** { *; }
-dontwarn com.google.zxing.**

# Media3 compatibility (all MediaSources and Extractors are instantiated directly without reflection)
-dontwarn androidx.media3.**
