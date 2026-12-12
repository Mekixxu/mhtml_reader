# Keep readable stack traces in release crash reports
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# jcifs-ng SMB protocol handlers and reflective SPI classes
-keep class jcifs.** { *; }
-dontwarn jcifs.**
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
-dontwarn org.slf4j.**

# Bouncy Castle reflective JCA provider classes required by jcifs-ng (NTLM MD4/MD5/RC4/DES, SMB2/3 SHA/AES)
-keep class org.bouncycastle.jce.provider.BouncyCastleProvider { *; }
-keep class org.bouncycastle.jcajce.provider.util.AlgorithmProvider { *; }
-keep class org.bouncycastle.jcajce.provider.digest.MD4 { *; }
-keep class org.bouncycastle.jcajce.provider.digest.MD4$* { *; }
-keep class org.bouncycastle.jcajce.provider.digest.MD5 { *; }
-keep class org.bouncycastle.jcajce.provider.digest.MD5$* { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA256 { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA256$* { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA512 { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA512$* { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.AES { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.AES$* { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.ARC4 { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.ARC4$* { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.DES { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.DES$* { *; }

# kotlinx.serialization backup DTOs and generated serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class core.backup.model.**$$serializer { *; }
-keepclassmembers class core.backup.model.** {
    *** Companion;
}
-keepclasseswithmembers class core.backup.model.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Room entities, DAOs, and database implementation
-keep class core.database.** { *; }
-keep class core.session.** { *; }

# WorkManager workers instantiated via reflection
-keep class com.html_reader.AppHistoryRetentionWorker { *; }
-keep class com.html_reader.AppOrphanCacheCleanupWorker { *; }

# Custom views inflated from XML layouts
-keep class core.reader.web.MeasuringWebView {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
