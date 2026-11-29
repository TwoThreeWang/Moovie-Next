# OkHttp 在不同平台上探测的可选依赖
-dontwarn okhttp3.internal.platform.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
# Conscrypt
-dontwarn org.conscrypt.**
-keep class org.conscrypt.** { *; }
