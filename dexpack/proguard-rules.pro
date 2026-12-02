# Public API that smali hooks call. Names must stay.
-keep public class com.thunder.glass.** { public *; }

# Everything else (including the bundled Kotlin stdlib) is moved into a private
# package so it never clashes with the Kotlin that SystemUI/Settings bundle themselves.
-repackageclasses 'com.thunder.glass.internal.r'
-allowaccessmodification

-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
-dontwarn kotlin.**
