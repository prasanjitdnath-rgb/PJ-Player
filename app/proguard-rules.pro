-keep class com.yausername.** { *; }
-keep class org.apache.commons.compress.** { *; }
-keep class com.sun.jna.** { *; }
-keep class org.vosk.** { *; }
-dontwarn java.awt.**

# libraries that use reflection or native callbacks
-keep class org.jaudiotagger.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-keepattributes Signature,*Annotation*,InnerClasses
-dontwarn java.beans.**
-dontwarn javax.**
-dontwarn org.slf4j.**
-dontwarn com.fasterxml.jackson.**

# optional XZ/7z codecs referenced by commons-compress but not used
-dontwarn org.tukaani.xz.**
