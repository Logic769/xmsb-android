# --- kotlinx.serialization ---
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class com.xmsb.app.data.model.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keep class com.xmsb.app.data.model.**$$serializer { *; }

# Joda-Time 可选注解（未引入 joda-convert，仅编译期注解引用）
-dontwarn org.joda.convert.**

# --- Retrofit / OkHttp ---
-dontwarn okhttp3.**
-dontwarn retrofit2.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-keepattributes Signature, Exceptions

# --- WebView JS 桥（详情页 XmsbBridge）---
-keepclassmembers class com.xmsb.app.ui.article.ArticleActivity$Bridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes *Annotation*
