-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod, SourceFile, LineNumberTable

# Firebase 从清单读取注册器类名，再反射调用无参构造方法。R8 完整模式只保留类名仍会裁掉构造方法。
-keep class * implements com.google.firebase.components.ComponentRegistrar {
    public <init>();
}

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

# Tinker 通过反射在业务类加载前创建 ApplicationLike 与 InlineFence。
-keep class com.anki.loomi.Loomi { *; }
-keep class com.anki.loomi.LoomiDelegate { *; }
-keep class com.anki.loomi.update.PatchBoot { *; }
-keep class com.tencent.tinker.** { *; }
-dontwarn com.tencent.tinker.**

# Vosk 使用 JNA Native.register 按方法名绑定本地函数，JNA 通过反射构造指针及读取字段。
-keep class org.vosk.** { *; }
-keep class com.sun.jna.** { *; }
# JNA 的桌面窗口辅助方法引用以下 AWT 类型，Android 语音路径不调用这些方法。
-dontwarn java.awt.Component
-dontwarn java.awt.GraphicsEnvironment
-dontwarn java.awt.HeadlessException
-dontwarn java.awt.Window
