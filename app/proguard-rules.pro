# Keep signature metadata for Kotlin serialization, JNI rules are supplied by :infrastructure-native.
-keepattributes Signature,*Annotation*,InnerClasses,EnclosingMethod
-keep,includedescriptorclasses class com.visionassistant.**$$serializer { *; }
-keepclassmembers class com.visionassistant.** {
    *** Companion;
}
-keepclasseswithmembers class com.visionassistant.** {
    kotlinx.serialization.KSerializer serializer(...);
}
