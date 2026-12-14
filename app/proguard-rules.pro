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

# Media3 ExoPlayer
-keep class androidx.media3.** { *; }
-dontwarn androidx.media3.**
