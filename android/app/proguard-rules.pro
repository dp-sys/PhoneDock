# Google Code Scanner 16.1.0 discovers ML Kit components at runtime.
# AGP 9+ R8 full mode otherwise removes their reflective constructors.
-keep class * implements com.google.firebase.components.ComponentRegistrar {
    public <init>();
}
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.gms.internal.mlkit_code_scanner.** { *; }
