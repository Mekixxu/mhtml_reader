# Keep readable stack traces in release crash reports
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# jcifs-ng SMB protocol handlers and reflective SPI classes
-keep class jcifs.** { *; }
-dontwarn jcifs.**
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
-dontwarn org.slf4j.**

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
