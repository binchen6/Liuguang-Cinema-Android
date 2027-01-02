-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*,Exceptions,SourceFile,LineNumberTable

# CatVod / TVBox / FongMi dynamic spider shims (loaded reflectively via JarFirstClassLoader)
-keep class com.github.catvod.** { *; }
-keep class com.fongmi.** { *; }
-keep class com.github.tvbox.** { *; }
-keep class com.alibaba.fastjson.** { *; }
-keep class com.lzy.okgo.** { *; }
-keep class com.orhanobut.logger.** { *; }
-keep class fi.iki.elonen.** { *; }
-keep class org.apache.commons.** { *; }
-keep class org.greenrobot.eventbus.** { *; }
-keep class androidx.preference.PreferenceManager { *; }
-keep class androidx.appcompat.app.AlertDialog { *; }
-keep class androidx.appcompat.app.AlertDialog$** { *; }
-keep class com.google.android.material.dialog.MaterialAlertDialogBuilder { *; }
-keep class com.google.zxing.** { *; }
-keep class com.journeyapps.barcodescanner.BarcodeEncoder { *; }

# Host libraries exposed to dynamic spider JARs
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
-keep class org.jsoup.** { *; }
-keep class com.google.gson.** { *; }
-keep class com.google.re2j.** { *; }
-keep class kotlin.jvm.internal.Intrinsics { *; }

# Host reflection, isolated process AIDL & directory hooks
-keep class cn.liuguang.cinema.catalog.DirectoryContext { *; }
-keep class cn.liuguang.cinema.catalog.DirectoryContext$** { *; }
-keep class cn.liuguang.cinema.catalog.DirectoryRuntime { *; }
-keep class cn.liuguang.cinema.catalog.JarFirstClassLoader { *; }
-keep class cn.liuguang.cinema.catalog.JarFirstClassLoader$** { *; }
-keep class cn.liuguang.cinema.catalog.LocalProxyEndpoint { *; }
-keep class cn.liuguang.cinema.catalog.DirectoryNativeCredentials { *; }
-keep class cn.liuguang.cinema.catalog.DirectoryTransport$Expired* { *; }
-keep enum cn.liuguang.cinema.catalog.DirectoryFault { *; }
-keep enum cn.liuguang.cinema.catalog.DirectoryGap { *; }
-keep class cn.liuguang.cinema.catalog.IDirectory** { *; }
-keep class cn.liuguang.cinema.catalog.IReadPublic** { *; }

# Local AARs without consumer proguard rules
-keep class com.os.widget.** { *; }

# Native / JNI engines
-keep class tv.danmaku.ijk.** { *; }
-keep class org.libtorrent4j.** { *; }

# Media3 & Coil ServiceLoader / reflection factories
-keep class androidx.media3.decoder.ffmpeg.** { *; }
-keepclasseswithmembers class androidx.media3.decoder.ffmpeg.** {
    native <methods>;
}
-keep,includedescriptorclasses class androidx.media3.decoder.ffmpeg.FfmpegAudioDecoder {
    private java.nio.ByteBuffer growOutputBuffer(androidx.media3.decoder.SimpleDecoderOutputBuffer, int);
}
-dontwarn androidx.media3.decoder.ffmpeg.**
-keep class androidx.media3.exoplayer.rtsp.** { *; }
-keep class androidx.media3.exoplayer.dash.** { *; }
-keep class androidx.media3.exoplayer.hls.** { *; }
-keep class androidx.media3.effect.** { *; }
-keep class androidx.media3.extractor.** { *; }
-keep class coil3.network.okhttp.** { *; }
-keep class coil3.svg.** { *; }

# Gson @SerializedName beans & Kotlin data models serialized reflectively
-keepclassmembers class * {
    @com.google.gson.annotations.SerializedName <fields>;
}

-dontwarn javax.annotation.**
-dontwarn org.codehaus.mojo.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn sun.misc.**
-dontwarn java.lang.invoke.**
-dontwarn kotlin.**
-dontwarn com.google.errorprone.**
-dontwarn org.slf4j.**
-dontwarn com.os.widget.**
