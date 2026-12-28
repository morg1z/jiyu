# Jiyu — ProGuard / R8 pravidla pro release build

# Hilt a Room dodávají vlastní consumer ProGuard pravidla v AAR a Room 2.x generuje
# veškeré mapování entit v compile-time přes KSP (žádná reflexe nad entitami).
# Zbytečná plošná `-keep` pravidla bránila R8 ve zmenšování a inliningu release DEXu.
-keepclassmembers class * {
    @dagger.hilt.android.lifecycle.HiltViewModel <init>(...);
    @javax.inject.Inject <init>(...);
    @javax.inject.Inject <fields>;
}

# Kotlin data class serialization (org.json nemá reflection ale pro jistotu)
-keepclassmembers class com.haise.jiyu.translate.** { *; }

# OkHttp + Okio (vlastní consumer rules uvnitř JARu; bez plošného -keep R8 odstraní
# nepoužité WebSocket/platform adaptéry a umožní inlining)
-dontwarn okhttp3.**
-dontwarn okio.**

# Coil
-dontwarn coil.**

# ML Kit
-keep class com.google.mlkit.** { *; }
-dontwarn com.google.mlkit.**

# ONNX Runtime (manga-ocr, bublinovy detektor) - nativni .so kod si Java tridy
# (OnnxTensor, TensorInfo, OrtSession, ...) hleda pres JNI GetMethodID/FindClass podle
# natvrdo zapsaneho nazvu (napr. "ai/onnxruntime/TensorInfo"). Bez -keep je R8 v release
# buildu prejmenuje/odstrani a nativni volani spadne na
# "JNI DETECTED ERROR IN APPLICATION: java_class == null" (fatalni SIGABRT primo v
# OrtSession.run, videno v produkcnim logcatu - appka pri prekladu tvrde spadla).
-keep class ai.onnxruntime.** { *; }
-keepclassmembers class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**

# Kotlin coroutines
-keepclassmembernames class kotlinx.** {
    volatile <fields>;
}
-dontwarn kotlinx.coroutines.**

# Kotlin metadata (needed for reflection-free coroutines)
-keep class kotlin.Metadata { *; }

# BuildConfig (must survive – used at runtime for API key)
-keep class com.haise.jiyu.BuildConfig { *; }

# Enum values (Room DownloadStatus)
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# WorkManager workers
-keep class com.haise.jiyu.download.** { *; }
-keepclassmembers class com.haise.jiyu.download.** { *; }
-keep class com.haise.jiyu.work.** { *; }
-keepclassmembers class com.haise.jiyu.work.** { *; }

# WebView JavascriptInterface (JiyuComixBridge) - stranka vola metody pres
# natvrdo zapsana jmena; bez keep je R8 prejmenuje a bridge je v release mrtvy.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Jsoup (čistá Java bez reflexe - bez plošného -keep R8 odstraní nepoužité části knihovny)
-dontwarn org.jsoup.**

# DataStore (dodává vlastní consumer ProGuard pravidla v AAR)
-dontwarn androidx.datastore.**

# Kotlinx serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class * {
    @kotlinx.serialization.SerialName <fields>;
}
-keep @kotlinx.serialization.Serializable class * { *; }

# Ktor (used by Supabase)
-dontwarn io.ktor.**
-keep class io.ktor.** { *; }
-keep class io.ktor.client.** { *; }

# Supabase
-dontwarn io.github.jan.supabase.**
-keep class io.github.jan.supabase.** { *; }

# ZXing (používáme jen QRCodeWriter - bez plošného -keep R8 zahodí 1D/2D dekodéry)
-dontwarn com.google.zxing.**

# slf4j - volitelná vazba na logovací backend, kterou si tahá tranzitivní závislost
# (Jsoup/Ktor). Za běhu se nepoužívá, slf4j si absenci backendu ošetří sám, ale R8 na ni
# jinak spadne jako na chybějící třídu.
-dontwarn org.slf4j.impl.StaticLoggerBinder

# Release build neloguje ladící/verbose/info výpisy (často obsahují text stránek z
# OCR/překladu nebo URL stránek ze scrapingů - audit SEC-4). Jen d/v/i - w/e
# zůstávají pro diagnostiku skutečných chyb.
-assumenosideeffects class android.util.Log {
    public static int d(...);
    public static int v(...);
    public static int i(...);
}

# --- Glance home-screen widgety ---
# Receiver tridy jsou z manifestu rooty, ale widget kompozice generuji tridy,
# ktere R8 beztechto pravidel ume odstripnout (prazdny widget v release buildu).
-keep class com.haise.jiyu.widget.** { *; }
-keepclassmembers class * extends androidx.glance.appwidget.GlanceAppWidget {
    <init>();
}
-keepclassmembers class * extends androidx.glance.appwidget.GlanceAppWidgetReceiver {
    <init>();
}
