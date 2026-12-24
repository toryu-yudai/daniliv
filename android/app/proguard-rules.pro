# Mantém nomes de arquivo e linha nos relatórios de erro.
-keepattributes SourceFile,LineNumberTable

# WebRTC: as classes nativas chamam métodos Java pelo nome (JNI).
-keep class org.webrtc.** { *; }
-keep class livekit.org.webrtc.** { *; }
-dontwarn org.webrtc.**
