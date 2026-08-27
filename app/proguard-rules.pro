# Vosk rules
-keep class org.vosk.** { *; }
-dontwarn org.vosk.**

# JNA rules
-dontwarn java.awt.**
-keep class com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.** { public *; }
-keepclassmembers class * implements com.sun.jna.** { public *; }
-keepclassmembers class com.sun.jna.** {
    native <methods>;
}
