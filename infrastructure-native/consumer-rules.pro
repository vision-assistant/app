# Both the native entry points and the token callback are looked up by literal JNI names.
-keep class com.visionassistant.data.nativebridge.NativeJniBridge {
    native <methods>;
}
-keep interface com.visionassistant.data.nativebridge.NativeJniBridge$TokenStreamCallback {
    public boolean onTokenChunk(java.lang.String);
}
-keep class * implements com.visionassistant.data.nativebridge.NativeJniBridge$TokenStreamCallback {
    public boolean onTokenChunk(java.lang.String);
}
