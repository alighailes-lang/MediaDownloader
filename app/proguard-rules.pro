-keepattributes Signature,*Annotation*,InnerClasses,EnclosingMethod

-keep class com.yausername.** { *; }
-dontwarn com.yausername.**

# Keep youtubedl-common classes intact (R8 optimize mode can break Kotlin
# abstract class/interface hierarchies used by ZipUtils/YoutubeDL.init).
-keep class com.yausername.youtubedl_common.** { *; }
-keep class com.yausername.youtubedl_common.utils.** { *; }
-keep class com.yausername.youtubedl_extractor.** { *; }
-dontwarn com.yausername.youtubedl_common.**
-dontwarn com.yausername.youtubedl_extractor.**

# Keep Kotlin metadata/reflection classes used by youtubedl-common.
-keep class kotlin.** { *; }
-dontwarn kotlin.**

-keep class okhttp3.** { *; }
-keep class okio.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

-keep class org.json.** { *; }
-keep class com.google.gson.** { *; }
-dontwarn com.google.gson.**

# Keep Apache Commons IO classes used by ZipUtils.unzip
-keep class org.apache.commons.io.** { *; }
-dontwarn org.apache.commons.io.**
