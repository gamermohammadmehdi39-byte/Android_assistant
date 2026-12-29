# Keep JNA and Vosk classes if minification is enabled later
-keep class com.sun.jna.** { *; }
-keep class org.vosk.** { *; }
-dontwarn java.awt.**
