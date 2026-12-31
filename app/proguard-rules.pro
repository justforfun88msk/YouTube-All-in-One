# Keep app classes, JNI native bridges, Media3, and OkHttp/JSON reflection targets
-keep class ru.charikov.ytmcar.** { *; }
-keep class hev.htproxy.** { *; }
-keep class androidx.media3.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn kotlin.annotations.**
