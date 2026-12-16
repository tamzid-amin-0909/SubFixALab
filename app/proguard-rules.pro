# AniLab Release R8 / ProGuard Configuration (v0.0.11)

# Keep SourceFile (renamed) and LineNumberTable so crash_report.txt preserves real stack line numbers
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Aggressive R8 obfuscation & package flattening for app code (UI, ViewModels, Player, Repositories, Utils)
-repackageclasses 'o'
-allowaccessmodification
-overloadaggressively
-obfuscationdictionary proguard-dict.txt
-classobfuscationdictionary proguard-dict.txt
-packageobfuscationdictionary proguard-dict.txt

# Strip verbose/debug/info Android Log calls in release while preserving crash & warning diagnostics
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

# Kotlin reflection, metadata, generics & annotations (required by Retrofit, Moshi & Kotlinx Coroutines)
-keep class kotlin.Metadata { *; }
-keepclassmembers class kotlin.Metadata { *; }
-keepattributes RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations,AnnotationDefault,Signature,InnerClasses,EnclosingMethod,*Annotation*

# Preserve Enum static helpers under R8 fullMode
-keepclassmembers class * extends java.lang.Enum {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Room Database & generated _Impl class-name contract
-keepnames class * extends androidx.room.RoomDatabase
-keepclassmembers class * extends androidx.room.RoomDatabase {
    public <init>();
}
-keep class com.example.data.local.AniLabDatabase_Impl { *; }

# Retrofit service interfaces & suspend continuations (signatures kept, names obfuscated)
-keep,allowobfuscation,allowshrinking interface com.example.data.remote.** { *; }
-keep,allowobfuscation,allowshrinking interface com.example.data.testapi.** { *; }
-keepclassmembers,allowshrinking,allowobfuscation interface * {
    @retrofit2.http.* <methods>;
}
-keep,allowobfuscation,allowshrinking class kotlin.coroutines.Continuation

# Moshi @JsonClass models & KSP-generated *JsonAdapter classes + @Json field bindings
-keepnames @com.squareup.moshi.JsonClass class *
-keepclassmembers @com.squareup.moshi.JsonClass class * {
    public <init>(...);
}
-keep class * extends com.squareup.moshi.JsonAdapter {
    public <init>(...);
}
-keepclassmembers,allowobfuscation,allowshrinking class * {
    @com.squareup.moshi.Json <fields>;
}

# Kotlinx Serialization serializers if present
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.example.**$$serializer { *; }

# Keep Coil & Media3 runtime-instantiated extractors/sources/decoders
-keep class coil.** { *; }
-keep class androidx.media3.** { *; }

-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn retrofit2.**
-dontwarn coil.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
