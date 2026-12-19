-keepattributes Signature,*Annotation*,InnerClasses,EnclosingMethod

-keep class com.yausername.** { *; }
-dontwarn com.yausername.**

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
