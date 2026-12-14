# Keep source file and line numbers for readable diagnostic crash traces.
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod

# CatVod / FongMi Spider runtime ABI: dynamically loaded DEX/JAR plugins invoke these classes directly.
-keep class com.github.catvod.** { *; }
-keep class com.fongmi.** { *; }
-keep class tv.herrin.kernel.** { *; }
-keep class tv.herrin.app.nativeplayback.** { *; }
-keep class fi.iki.elonen.** { *; }

# Keep HTTP, JSON, logging, Glide, Brotli, Preference, and charset libraries that Spider JARs may resolve against host classpath.
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
-keep class com.google.gson.** { *; }
-keep class com.orhanobut.logger.** { *; }
-keep class org.mozilla.universalchardet.** { *; }
-keep class com.google.zxing.** { *; }
-keep class com.bumptech.glide.** { *; }
-keep class org.brotli.** { *; }
-keep class androidx.preference.** { *; }

# Keep Sardine WebDAV + SimpleXML reflective models.
-keep class com.thegrizzlylabs.sardineandroid.** { *; }
-keep class org.simpleframework.xml.** { *; }

# Keep the existing Media3 extension ABI.
-keep class androidx.media3.exoplayer.** { *; }

# NextLib JNI looks up these classes, methods and fields by their Java ABI.
-keep class io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegAudioDecoder {
    native <methods>;
    java.nio.ByteBuffer growOutputBuffer(androidx.media3.decoder.SimpleDecoderOutputBuffer, int);
}
-keepnames class androidx.media3.decoder.SimpleDecoderOutputBuffer
-keep class io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegVideoDecoder { native <methods>; }
-keep class io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegLibrary { native <methods>; }
-keep class androidx.media3.decoder.VideoDecoderOutputBuffer { *; }
-keepclassmembers class androidx.media3.decoder.DecoderOutputBuffer { long timeUs; }

# Keep SMBJ / BouncyCastle / ASN.1 reflection classes.
-keep class com.hierynomus.** { *; }
-keep class net.engio.** { *; }
-dontwarn com.hierynomus.**
-dontwarn org.bouncycastle.**
-dontwarn javax.el.**
-dontwarn javax.naming.**
-dontwarn java.lang.management.**
-dontwarn java.awt.**
-dontwarn javax.imageio.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn org.codehaus.mojo.**
-dontwarn com.sun.jna.**
-dontwarn okio.**
-dontwarn com.google.errorprone.**
-dontwarn com.google.j2objc.**
-dontwarn org.checkerframework.**
-dontwarn org.slf4j.**
-dontwarn kotlin.annotations.**

# Parse.extUrl()/mixMap() serialize these unannotated field names into CatVod's cat_ext.
-keepclassmembers class tv.herrin.app.fongmi.parse.Parse$Ext {
    java.util.List flag;
    java.util.Map header;
}
