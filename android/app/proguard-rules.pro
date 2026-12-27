# Keep kotlinx.serialization generated serializers and Companion classes
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.localtransfer.protocol.**$$serializer { *; }
-keepclassmembers class com.localtransfer.protocol.** {
    *** Companion;
}
-keepclasseswithmembers class com.localtransfer.protocol.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.localtransfer.storage.**$$serializer { *; }
-keepclassmembers class com.localtransfer.storage.** {
    *** Companion;
}
-keepclasseswithmembers class com.localtransfer.storage.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# BouncyCastle
-dontwarn org.bouncycastle.**
-keep class org.bouncycastle.** { *; }
