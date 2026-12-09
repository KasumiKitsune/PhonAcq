# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.kts.

# Preserve stack trace diagnostics, generic signatures, and Kotlin/Room annotations
-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,EnclosingMethod,*Annotation*
-renamesourcefileattribute SourceFile

# 1. Native JNI bridge (`libtg_jni.so`)
-keep class com.example.audio.TgAcousticJni {
    native <methods>;
    public static *;
}
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# 2. Acoustic alignment & JNI wire models (`AcousticAlignModels.kt` & `AcousticPhonologyModels.kt`)
-keep class com.example.audio.AcousticEngineMode { *; }
-keep class com.example.audio.AcousticEngineMode$* { *; }
-keep class com.example.audio.NeuralVadSegment { *; }
-keep class com.example.audio.NeuralVadResult { *; }
-keep class com.example.audio.NeuralAlignResult { *; }
-keep class com.example.audio.SegAcousticProfile { *; }
-keep class com.example.audio.SegAcousticProfile$* { *; }
-keep class com.example.audio.NeuralVadPosteriors { *; }
-keep class com.example.audio.NeuralVadPosteriors$* { *; }
-keep class com.example.audio.NeuralSnapResult { *; }
-keep class com.example.audio.TextSplitPriorPlan { *; }
-keep class com.example.audio.RawFieldPcm { *; }
-keep class com.example.audio.AuxDenoisedPcm { *; }
-keep class com.example.audio.NeuralPitchTrack { *; }
-keep class com.example.audio.AcousticAlignJsonCodec { *; }
-keep class com.example.audio.AcousticAlignJsonCodec$* { *; }
-keep class com.example.audio.AcousticAlignPlatformBridge { *; }

# 3. Room Database, @Database / @Entity / @Dao classes & query projection tuples
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Database class com.example.data.** { *; }
-keep @androidx.room.Entity class com.example.data.** { *; }
-keep @androidx.room.Dao interface com.example.data.** { *; }
-keep class com.example.data.** { *; }

# 4. Wireless link protocol & JSON serialization models (`WirelessLinkModels.kt`)
-keep class com.example.link.** { *; }
-keepclassmembers enum com.example.link.* {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# 5. Reflection-accessed classes (`AcousticFeatureDiskCache` NIO reflection & enums)
-keep class com.example.audio.AcousticFeatureDiskCache* { *; }
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# 6. Keep BuildConfig & Android component entrypoints
-keep class com.example.BuildConfig { *; }
