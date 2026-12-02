# Aturan R8 / ProGuard untuk NIMEKO

-keep class org.videolan.libvlc.** { *; }
-dontwarn org.videolan.libvlc.**

# Pertahankan WebView JS bridge (jika digunakan) & model Room
-keep class com.example.data.SavedAnime { *; }
-keep class com.example.data.HistoryAnime { *; }
-keepclassmembers class * extends androidx.room.RoomDatabase {
    <init>(...);
}

# OkHttp & Jsoup compatibility
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.jsoup.nodes.**
