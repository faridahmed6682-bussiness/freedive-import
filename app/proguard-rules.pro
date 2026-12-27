# Preserve source file and line numbers so crash traces can be deobfuscated
# with app/build/outputs/mapping/release/mapping.txt.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# WebRTC invokes Java/Kotlin classes and callbacks from native JNI code.
-keep class org.webrtc.** { *; }
-keep interface org.webrtc.** { *; }
-keepattributes *Annotation*

# Keep our OkHttp / ML Kit / WebKit consumer rules working without spurious warnings
# from optional compile-only desktop/platform annotations.
-dontwarn java.lang.instrument.**
-dontwarn java.lang.management.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
