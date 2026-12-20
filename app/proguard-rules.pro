# 1 Crore release obfuscation (owner order 20 Dec 2026: reverse
# engineering se copy rokna). R8 on hai; neeche woh keep-rules hain
# jin ke baghair app toot sakti hai. Phone test lazmi hai release se pehle.
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Firebase / Firestore (reflection + generic signatures)
-keep class com.google.firebase.** { *; }
-keep class com.google.android.gms.** { *; }
-keep class com.example.data.remote.** { *; }

# Room
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Entity class * { *; }
-keep class com.example.data.local.** { *; }
-dontwarn androidx.room.paging.**

# Kotlin coroutines / serialization-free JSON (org.json is framework)
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembers class kotlinx.coroutines.** { volatile <fields>; }
-dontwarn kotlinx.coroutines.**

# Compose
-keep class androidx.compose.** { *; }
-dontwarn androidx.compose.**

# App entry points named from Manifest / widgets / receivers
-keep class com.example.MainActivity { *; }
-keep class com.example.OneCroreApp { *; }
-keep class com.example.widget.** { *; }
-keep class com.example.floating.** { *; }
-keep class com.example.notifications.** { *; }
-keep class com.example.update.** { *; }
-keep class com.example.announcements.AnnouncementMessagingService { *; }
