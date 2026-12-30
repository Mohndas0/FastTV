# Keep line numbers for crash stack traces
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# kotlinx.serialization DTOs and generated serializers
-keepattributes *Annotation*,InnerClasses,Signature
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.fasttv.app.**$$serializer { *; }
-keepclassmembers class com.fasttv.app.** {
    *** Companion;
}
-keepclasseswithmembers class com.fasttv.app.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep @kotlinx.serialization.Serializable class com.fasttv.app.** { *; }

# Junrar (RAR4 archive extraction for Arabic subtitles)
-keep class com.github.junrar.** { *; }
-dontwarn com.github.junrar.**

# Keep Ktor CIO server and core runtime
-keep class io.ktor.** { *; }
-keep interface io.ktor.** { *; }
-dontwarn io.ktor.**

# Coroutines
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}
-dontwarn kotlinx.atomicfu.**

# SLF4J NOP
-dontwarn org.slf4j.**
-keep class org.slf4j.impl.** { *; }

# OkHttp / Okio optional runtime refs
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# JVM-only classes referenced optionally by Ktor/OkHttp/SLF4J
-dontwarn java.lang.management.**
-dontwarn javax.naming.**
-dontwarn java.nio.file.**
-dontwarn java.awt.**
-dontwarn javax.swing.**
