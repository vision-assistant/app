-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keep,includedescriptorclasses class com.visionassistant.infrastructure.android.catalog.**$$serializer { *; }
-keepclassmembers class com.visionassistant.infrastructure.android.catalog.** {
    *** Companion;
}
-keepclasseswithmembers class com.visionassistant.infrastructure.android.catalog.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-dontwarn sun.misc.Unsafe
