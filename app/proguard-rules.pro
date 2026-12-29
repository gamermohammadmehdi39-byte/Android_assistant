# Keep JNA, Vosk, and MediaPipe classes if minification is enabled later
-keep class com.sun.jna.** { *; }
-keep class org.vosk.** { *; }
-keep class com.google.mediapipe.** { *; }
-dontwarn java.awt.**
