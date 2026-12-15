package com.example.widget

import android.content.Context
import com.example.data.local.AppDatabase
import com.example.sync.NetworkMonitor
import com.example.sync.SyncWorker
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.time.LocalDate

data class WidgetCountsSnapshot(
    val userId: String,
    val todayCount: Long,
    val totalCount: Long,
    // Round 1 Area A: false when the tap was refused (no signed-in
    // user) so callers do not flash a count for a tap that never landed.
    val accepted: Boolean = true
)

/**
 * Shared persistence bridge ensuring the Home-Screen Widget, the Floating Counter Button,
 * and the main app all read and write to the exact same local Room database + auto-sync.
 */
object WidgetAndFloatingBridge {
    const val BATCH_SYNC_TAP_THRESHOLD = 100L
    // R3-P2-27: the fallback id for taps made before any sign-in. Counts
    // written under it were orphaned on sign-in (nothing migrates them), so
    // the write paths refuse to count under it — see incrementCountAndSync.
    const val FALLBACK_USER_ID = "local_default_user"
    private const val PREFS_NAME = "one_crore_widget_floating_prefs"
    private const val KEY_ACTIVE_USER_ID = "active_user_id"
    private const val KEY_CACHED_TODAY_COUNT = "cached_today_count"
    private const val KEY_CACHED_TOTAL_COUNT = "cached_total_count"
    private const val KEY_CACHED_DATE_KEY = "cached_date_key"
    private const val KEY_CACHED_USER_ID = "cached_user_id"
    private const val KEY_SIGNED_OUT = "signed_out"
    private const val KEY_UNSYNCED_TAP_COUNT = "unsynced_tap_count"

    private val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun setActiveUserId(context: Context, userId: String?) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Round 1 Area A: the cached counts belong to one user. Sign-out
        // (userId == null, called from the sign-out path) and switching
        // accounts must clear them — the widget kept showing the
        // previous user's today/total after sign-out, and the next user
        // inherited them until the first refresh landed. The unsynced
        // tap counter is per-user too. KEY_SIGNED_OUT also stops
        // resolveUserId's database fallback from resurrecting the
        // signed-out user (their profile row is still in Room).
        val previousUserId = prefs.getString(KEY_ACTIVE_USER_ID, null)
        val editor = prefs.edit()
        if (userId.isNullOrBlank()) {
            editor.remove(KEY_ACTIVE_USER_ID)
            editor.putBoolean(KEY_SIGNED_OUT, true)
            clearCachedCounts(editor)
        } else {
            val trimmed = userId.trim()
            editor.putString(KEY_ACTIVE_USER_ID, trimmed)
            editor.remove(KEY_SIGNED_OUT)
            // Round 2 Area A P2-6: also clear when there was no stored
            // active user but a cache owned by someone else exists
            // (sign-out cleared the active id in an older build, or
            // the cache outlived it) — getCachedCounts already hid
            // it, but it must not survive to be re-attributed.
            val cachedOwner = prefs.getString(KEY_CACHED_USER_ID, null)
            if ((previousUserId != null && previousUserId != trimmed) ||
                (cachedOwner != null && cachedOwner != trimmed)
            ) {
                clearCachedCounts(editor)
            }
        }
        editor.apply()
    }

    private fun clearCachedCounts(editor: android.content.SharedPreferences.Editor) {
        editor.remove(KEY_CACHED_TODAY_COUNT)
        editor.remove(KEY_CACHED_TOTAL_COUNT)
        editor.remove(KEY_CACHED_DATE_KEY)
        editor.remove(KEY_CACHED_USER_ID)
        editor.putLong(KEY_UNSYNCED_TAP_COUNT, 0L)
    }

    fun getStoredActiveUserId(context: Context): String? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_ACTIVE_USER_ID, null)?.takeIf { it.isNotBlank() }
    }

    fun getUnsyncedTapCount(context: Context): Long {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getLong(KEY_UNSYNCED_TAP_COUNT, 0L).coerceAtLeast(0L)
    }

    fun resetUnsyncedTapCount(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_UNSYNCED_TAP_COUNT, 0L)
            .apply()
    }

    fun cacheLatestCounts(
        context: Context,
        todayCount: Long,
        totalCount: Long,
        dateKey: String = LocalDate.now().toString(),
        // Round 1 Area A: the cache is keyed by its owner. Callers that
        // resolved a user pass it; the rest fall back to the stored
        // active user. With no owner the counts are not cached at all —
        // anonymous counts would leak to whoever signs in next.
        userId: String? = null
    ) {
        if (userId?.trim() == FALLBACK_USER_ID) return
        val explicitOwner = userId?.trim()?.takeIf { it.isNotBlank() }
        val activeUserId = getStoredActiveUserId(context)
        // Round 2 Area A P2-6: counts resolved for a user who is no
        // longer the active user (account switched / signed out
        // while the read was in flight) must not be cached — they
        // rendered as the new user's counts. Signed-out (no active
        // user) caches nothing either.
        if (explicitOwner != null && explicitOwner != activeUserId) return
        val ownerId = explicitOwner ?: activeUserId ?: return
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_CACHED_TODAY_COUNT, todayCount.coerceAtLeast(0L))
            .putLong(KEY_CACHED_TOTAL_COUNT, totalCount.coerceAtLeast(0L))
            .putString(KEY_CACHED_DATE_KEY, dateKey)
            .putString(KEY_CACHED_USER_ID, ownerId)
            .apply()
    }

    fun getCachedCounts(
        context: Context,
        todayKey: String = LocalDate.now().toString()
    ): Pair<Long, Long> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Round 1 Area A: only the active user's cache is readable —
        // after sign-out or an account switch the previous user's
        // counts must not render, even before the async refresh lands.
        val activeUserId = getStoredActiveUserId(context)
        val cachedUserId = prefs.getString(KEY_CACHED_USER_ID, null)
        if (activeUserId == null || cachedUserId != activeUserId) {
            return 0L to 0L
        }
        val storedDate = prefs.getString(KEY_CACHED_DATE_KEY, null)
        val today = if (storedDate == todayKey) {
            prefs.getLong(KEY_CACHED_TODAY_COUNT, 0L).coerceAtLeast(0L)
        } else {
            0L
        }
        val total = prefs.getLong(KEY_CACHED_TOTAL_COUNT, 0L).coerceAtLeast(0L)
        return today to total
    }

    suspend fun resolveUserId(
        context: Context,
        db: AppDatabase = AppDatabase.getInstance(context),
        userIdOverride: String? = null
    ): String {
        if (!userIdOverride.isNullOrBlank()) return userIdOverride.trim()
        getStoredActiveUserId(context)?.let { return it }
        val firebaseUid = runCatching { Firebase.auth.currentUser?.uid }.getOrNull()
        if (!firebaseUid.isNullOrBlank()) {
            setActiveUserId(context, firebaseUid)
            return firebaseUid
        }
        // Round 1 Area A: after an explicit sign-out the database
        // fallback must not resurrect that user — their profile row
        // stays in Room, so "latest profile" IS the signed-out user.
        val signedOut = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SIGNED_OUT, false)
        if (signedOut) return FALLBACK_USER_ID
        val latestFromDb = runCatching { db.userProfileDao().getLatestUserId() }.getOrNull()
        if (!latestFromDb.isNullOrBlank()) {
            setActiveUserId(context, latestFromDb)
            return latestFromDb
        }
        return FALLBACK_USER_ID
    }

    /** Synchronous check for a real signed-in/stored user (no DB read). */
    fun hasRealUserId(context: Context): Boolean {
        val appContext = context.applicationContext
        if (!getStoredActiveUserId(appContext).isNullOrBlank()) return true
        return runCatching { Firebase.auth.currentUser?.uid }.getOrNull()?.isNotBlank() == true
    }

    suspend fun readCountsFromDatabase(
        context: Context,
        db: AppDatabase = AppDatabase.getInstance(context),
        userIdOverride: String? = null,
        todayKey: String = LocalDate.now().toString()
    ): WidgetCountsSnapshot {
        val userId = resolveUserId(context, db, userIdOverride)
        val dailyDao = db.dailyCountDao()
        val todayCount = dailyDao.getDay(userId, todayKey)?.count ?: 0L
        val totalCount = dailyDao.getTotalCountOnce(userId)
        cacheLatestCounts(context, todayCount, totalCount, todayKey, userId = userId)
        return WidgetCountsSnapshot(
            userId = userId,
            todayCount = todayCount,
            totalCount = totalCount
        )
    }

    suspend fun incrementCountAndSync(
        context: Context,
        delta: Long = 1L,
        db: AppDatabase = AppDatabase.getInstance(context),
        userIdOverride: String? = null,
        todayKey: String = LocalDate.now().toString(),
        nowMillis: Long = System.currentTimeMillis()
    ): WidgetCountsSnapshot {
        val appContext = context.applicationContext
        val userId = resolveUserId(appContext, db, userIdOverride)
        // R3-P2-27: never count under the fallback id — those taps were
        // orphaned on sign-in. Refuse the write (and the sync queue) and
        // return an empty snapshot; the user must sign in first.
        if (userId == FALLBACK_USER_ID) {
            return WidgetCountsSnapshot(
                userId = userId, todayCount = 0L, totalCount = 0L, accepted = false
            )
        }
        val dailyDao = db.dailyCountDao()
        if (delta > 0L) {
            // Round 1 Area A: stamp the day with the target in force,
            // like DuroodRepository.incrementCount — pill/widget taps
            // created the day with target 0, so History judged it by
            // whatever target was set later (R4-C9).
            val target = runCatching { db.userProfileDao().getProfile(userId)?.dailyTarget }
                .getOrNull()?.takeIf { it > 0 }
                ?: com.example.data.DuroodRepository.DEFAULT_DAILY_TARGET
            dailyDao.incrementDay(
                userId = userId,
                dateKey = todayKey,
                delta = delta,
                nowMillis = nowMillis,
                target = target
            )
        }
        val todayCount = dailyDao.getDay(userId, todayKey)?.count ?: 0L
        val totalCount = dailyDao.getTotalCountOnce(userId)
        cacheLatestCounts(appContext, todayCount, totalCount, todayKey, userId = userId)
        OneCroreWidgetProvider.updateAllWidgetsWithCounts(appContext, todayCount, totalCount, userId = userId)

        // Queue background WorkManager outbox sync (NO cloud write per single tap)
        SyncWorker.enqueueWhenOnline(appContext)

        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val newUnsyncedTaps = prefs.getLong(KEY_UNSYNCED_TAP_COUNT, 0L) + 1L
        if (newUnsyncedTaps >= BATCH_SYNC_TAP_THRESHOLD) {
            prefs.edit().putLong(KEY_UNSYNCED_TAP_COUNT, 0L).apply()
            if (NetworkMonitor.isCurrentlyOnline(appContext)) {
                bridgeScope.launch {
                    runCatching {
                        com.example.data.DuroodRepository(appContext).syncWithCloud()
                    }
                }
            }
        } else {
            prefs.edit().putLong(KEY_UNSYNCED_TAP_COUNT, newUnsyncedTaps).apply()
        }

        return WidgetCountsSnapshot(
            userId = userId,
            todayCount = todayCount,
            totalCount = totalCount
        )
    }

    fun refreshWidgetsFromDatabaseAsync(
        context: Context,
        todayCountHint: Long? = null,
        totalCountHint: Long? = null,
        // Round 2 Area A P2-6: hint counts are keyed to their owner;
        // without an owner they are attributed to the active user
        // only at call time (legacy callers), never across a switch.
        userId: String? = null
    ) {
        val appContext = context.applicationContext
        if (todayCountHint != null && totalCountHint != null) {
            cacheLatestCounts(appContext, todayCountHint, totalCountHint, userId = userId)
            OneCroreWidgetProvider.updateAllWidgetsWithCounts(
                appContext, todayCountHint, totalCountHint, userId = userId
            )
            return
        }
        bridgeScope.launch {
            val snap = readCountsFromDatabase(appContext)
            OneCroreWidgetProvider.updateAllWidgetsWithCounts(
                context = appContext,
                todayCount = snap.todayCount,
                totalCount = snap.totalCount,
                userId = snap.userId
            )
        }
    }

    fun resetForTest(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }
}
