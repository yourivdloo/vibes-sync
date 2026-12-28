# Alleen ongebruikte code weghalen (kleinere APK). Niets hernoemen en niets herschrijven:
# zo blijven foutmeldingen leesbaar en kan reflectie niet stukgaan.
-dontobfuscate
-dontoptimize

# De yt-dlp-bibliotheek en wat zij gebruikt helemaal laten staan (Jackson leest json via reflectie).
-keep class com.yausername.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-keep class org.apache.commons.** { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,SourceFile,LineNumberTable

# Onze eigen code ook helemaal (klein, en dan kan er zeker niets wegvallen).
-keep class app.vibessync.** { *; }

-dontwarn com.fasterxml.jackson.**
-dontwarn org.apache.commons.**
-dontwarn java.beans.**
-dontwarn org.tukaani.xz.**
-dontwarn org.brotli.**
-dontwarn com.github.luben.**
-dontwarn org.objectweb.asm.**
