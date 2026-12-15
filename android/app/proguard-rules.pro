-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod, SourceFile, LineNumberTable

# Koin SPI (ServiceLoader)
-keep interface com.anki.loomi.model.KoinModuleProvider { *; }
-keep class * implements com.anki.loomi.model.KoinModuleProvider { <init>(); }

# Kotlinx Serialization
-keep,includedescriptorclasses class com.anki.loomi.**$$serializer { *; }
-keepclassmembers class com.anki.loomi.** {
    *** Companion;
}
-keepclasseswithmembers class com.anki.loomi.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep @kotlinx.serialization.Serializable class com.anki.loomi.** { *; }

# Room + SQLCipher
-keep class * extends androidx.room.RoomDatabase { *; }
-keep class com.anki.loomi.database.** { *; }
-keep class net.zetetic.** { *; }

# WebRTC & MapLibre JNI
-keep class org.webrtc.** { *; }
-keep class io.getstream.webrtc.** { *; }
-keep class org.maplibre.** { *; }

# WorkManager & Lunar Calendar
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class com.nlf.calendar.** { *; }
