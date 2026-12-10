# ==============================================================================
# ShareLy (com.sharely.share) - ProGuard / R8 Rules
# ==============================================================================

-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations

# ------------------------------------------------------------------------------
# Ktor Server & CIO Engine
# ------------------------------------------------------------------------------
-keep class io.ktor.** { *; }
-keep interface io.ktor.** { *; }
-keep class kotlinx.io.** { *; }
-dontwarn io.ktor.**
-dontwarn java.lang.management.**
-dontwarn org.slf4j.**
-dontwarn com.typesafe.config.**
-dontwarn io.netty.**

# ------------------------------------------------------------------------------
# kotlinx.serialization
# ------------------------------------------------------------------------------
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}
-if @kotlinx.serialization.Serializable class ** {
    static **$* *;
}
-keepnames class <2>$$serializer
-keepclassmembers class **$* {
    *** serializer(...);
}
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1>$$serializer {
    <1>$$serializer INSTANCE;
    kotlinx.serialization.KSerializer[] childSerializers();
}
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# ------------------------------------------------------------------------------
# Kotlin Coroutines & AtomicFU
# ------------------------------------------------------------------------------
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}
-dontwarn kotlinx.atomicfu.**

# ------------------------------------------------------------------------------
# Room Database (KSP)
# ------------------------------------------------------------------------------
-keep class * extends androidx.room.RoomDatabase {
    <init>();
}
-keep @androidx.room.Database class * { *; }
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao interface * { *; }
-keep class com.sharely.share.data.db.** { *; }

# ------------------------------------------------------------------------------
# ZXing (QR Generation & Decoding)
# ------------------------------------------------------------------------------
-keep class com.google.zxing.** { *; }
-dontwarn com.google.zxing.**

# ------------------------------------------------------------------------------
# CameraX
# ------------------------------------------------------------------------------
-keep class androidx.camera.camera2.Camera2Config$DefaultProvider { *; }

# WebRTC JNI and Firebase Realtime Database's reflective models.
-keep class org.webrtc.** { *; }
-keep class com.sharely.share.p2p.signaling.model.** { *; }
-keepclassmembers class com.google.firebase.database.** { @com.google.firebase.database.PropertyName <methods>; }
