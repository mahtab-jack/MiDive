# Keep serialization metadata
-keepattributes *Annotation*, InnerClasses, Signature
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.midive.agent.**$$serializer { *; }
-keepclassmembers class com.midive.agent.** {
    *** Companion;
}
-keep class com.midive.agent.data.** { *; }
-keep class com.midive.agent.debug.** { *; }
-keepclasseswithmembernames class com.midive.agent.voice.WhisperLocalClient {
    native <methods>;
}
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
