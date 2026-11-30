# ProGuard rules for Unpackr release optimization

# Engine & Models
-keepattributes Signature, InnerClasses, EnclosingMethod
-keep class com.unpackr.engine.** {
    *;
}

# OkHttp & Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-keep class okhttp3.** { *; }
-keep class okio.** { *; }

# Kotlin Coroutines
-keep class kotlinx.coroutines.** { *; }

# Preserve Line Numbers for Crash Stack Traces
-keepattributes SourceFile,LineNumberTable
