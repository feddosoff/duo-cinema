# DuoCinema ProGuard rules
-keep class com.duocinema.domain.model.** { *; }
-keep class com.duocinema.catalog.** { *; }
-keep class com.duocinema.data.** { *; }
-keep class org.libtorrent4j.** { *; }
-dontwarn org.libtorrent4j.**
-dontwarn io.ktor.**
