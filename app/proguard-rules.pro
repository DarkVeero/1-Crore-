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

# Fix 156 (21 Dec 2026, owner phone verdict on code 155: group create /
# invite join / sync all dead with "Couldn't reach the server"): the
# first R8 build renamed every class not kept above. Two proven breaks:
# 1. WorkManager stores the worker class NAME in its database.
#    SyncWorker + LocalDataSyncWorker + AnnouncementFcmRetryWorker were
#    renamed, so work scheduled by pre-155 builds (periodic sync uses
#    KEEP, so it is never replaced) pointed at a class that no longer
#    exists — background sync silently never ran again. Keep every
#    worker's name + the constructor WorkManager reflects on.
-keep class * extends androidx.work.ListenableWorker {
    <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class androidx.work.** { *; }
-dontwarn androidx.work.**
# 2. Firestore's transport is gRPC + protobuf-lite, loaded through
#    ServiceLoader files and reflection (AndroidChannelBuilder resolves
#    OkHttpChannelProvider reflectively; generated proto classes are
#    reached through registries). None of it was kept in code 155.
#    Keep the whole transport stack unrenamed — it is library code,
#    obfuscating it buys nothing and risks the server connection.
-keep class io.grpc.** { *; }
-keep class com.google.protobuf.** { *; }
-keep class com.google.firestore.** { *; }
-keep class com.google.api.** { *; }
-keep class com.google.cloud.** { *; }
-keep class com.google.auth.** { *; }
-dontwarn io.grpc.**
-dontwarn com.google.protobuf.**
# OkHttp (gRPC transport + manifest/data downloads) reflects on
# platform/TLS classes by name; Moshi reflects on model classes;
# Credential Manager / Google ID and DataStore have reflective entry
# points. Keep them whole for the same reason.
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
-keep class com.squareup.moshi.** { *; }
-keep class androidx.credentials.** { *; }
-keep class com.google.android.libraries.identity.googleid.** { *; }
-keep class androidx.datastore.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn com.squareup.moshi.**
