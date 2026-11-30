package com.example.data

import android.content.Context
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class GlobalCounterStats(
    val totalCount: Long,
    val userCount: Long,
    val fetchedAtMillis: Long,
    val sentMilestones: List<Long> = emptyList(),
    // Fix 160 (Round 10 L3-P2-4): the server's updatedAtMillis from
    // stats/global — when the hourly aggregate last wrote the doc. 0 =
    // unknown (caches written before this field existed); the subtitle
    // then falls back to fetchedAtMillis.
    val serverUpdatedAtMillis: Long = 0L
)

object GlobalStatsCache {
    // Auto extras (user order 30 Nov 2026): the app display follows the
    // cloud within 30 minutes, not an hour — total Durood + total users
    // update automatically. One stats/global doc read per fetch; even at
    // 100 users fetching every 30 min while the app is open that is far
    // inside the Spark free tier.
    const val CACHE_TTL_MILLIS = 30L * 60L * 1000L
    // Fix 160 (Round 10 L3-P2-4): older than this, the Home total is
    // flagged as possibly out of date — the hourly aggregate normally
    // rewrites stats/global every hour, so 2 h means the job (or the
    // fetch) has missed at least one run.
    const val GLOBAL_STATS_STALE_WARN_MILLIS = 2L * 60L * 60L * 1000L
    private const val PREFS_NAME = "one_crore_global_stats_cache"
    private const val KEY_HAS_VALUE = "has_value"
    private const val KEY_TOTAL_COUNT = "total_count"
    private const val KEY_USER_COUNT = "user_count"
    private const val KEY_FETCHED_AT_MILLIS = "fetched_at_millis"
    private const val KEY_SERVER_UPDATED_AT_MILLIS = "server_updated_at_millis"
    private const val KEY_SENT_MILESTONES = "sent_milestones"

    fun shouldFetchFromServer(
        cached: GlobalCounterStats?,
        nowMillis: Long,
        isOnline: Boolean
    ): Boolean {
        if (!isOnline) return false
        if (cached == null) return true
        if (cached.fetchedAtMillis <= 0L) return true
        val ageMillis = nowMillis - cached.fetchedAtMillis
        return ageMillis < 0L || ageMillis >= CACHE_TTL_MILLIS
    }

    private fun parseNonNegativeLong(raw: Any?): Long? {
        val value = when (raw) {
            is Number -> raw.toLong()
            is String -> {
                val cleaned = raw.trim().replace(",", "")
                cleaned.toLongOrNull() ?: cleaned.toDoubleOrNull()?.toLong()
            }
            else -> null
        }
        return value?.takeIf { it >= 0L }
    }

    internal fun parseMilestoneList(raw: Any?): List<Long> {
        val items: Collection<*> = when (raw) {
            is Iterable<*> -> raw.toList()
            is Array<*> -> raw.toList()
            is Map<*, *> -> raw.entries.filter { (_, v) -> v != false && v != null }.map { it.key }
            else -> emptyList<Any?>()
        }
        return items.mapNotNull { entry ->
            when (entry) {
                is Number -> entry.toLong().takeIf { it > 0L }
                is String -> {
                    val trimmed = entry.trim()
                    val digits = trimmed.removePrefix("milestone_").replace(",", "")
                    digits.toLongOrNull()?.takeIf { it > 0L }
                }
                else -> null
            }
        }.distinct().sorted()
    }

    fun parseGlobalStatsDocument(
        exists: Boolean,
        data: Map<String, Any?>?,
        fetchedAtMillis: Long
    ): GlobalCounterStats? {
        if (!exists || data == null) return null
        val totalCount = parseNonNegativeLong(data["totalCount"]) ?: return null
        val userCount = parseNonNegativeLong(data["userCount"]) ?: return null
        val sentMilestones = parseMilestoneList(
            data["sentMilestones"] ?: data["milestonesSent"] ?: data["milestones"]
        )
        // Fix 160 (Round 10 L3-P2-4): the aggregate writes updatedAtMillis
        // on every hourly run; the app reads it so Home can show how old
        // the global total really is (see formatSubtitleLine).
        val serverUpdatedAtMillis = parseNonNegativeLong(data["updatedAtMillis"]) ?: 0L
        return GlobalCounterStats(
            totalCount = totalCount,
            userCount = userCount,
            fetchedAtMillis = fetchedAtMillis.coerceAtLeast(1L),
            sentMilestones = sentMilestones,
            serverUpdatedAtMillis = serverUpdatedAtMillis
        )
    }

    fun formatTotalLine(totalCount: Long): String {
        val formatted = NumberFormat.getNumberInstance(Locale.US).format(totalCount)
        return "Everyone together: $formatted Durood"
    }

    fun formatUsersLine(userCount: Long): String {
        val formatted = NumberFormat.getNumberInstance(Locale.US).format(userCount)
        return "$formatted users"
    }

    fun formatSubtitleLine(
        isOnline: Boolean,
        fetchedAtMillis: Long,
        nowMillis: Long = System.currentTimeMillis(),
        // Fix 160 (Round 10 L3-P2-4): the server's updatedAtMillis — the
        // age that matters. A phone that fetched 5 minutes ago can still
        // show a total hours old if the hourly aggregate died, and the old
        // text only showed the local fetch age (and only when offline).
        // Falls back to fetchedAtMillis for caches written before the
        // field existed. Older than ~2 h, the line warns instead of
        // quietly showing a stale total.
        serverUpdatedAtMillis: Long = 0L
    ): String {
        val ageBaseMillis = if (serverUpdatedAtMillis > 0L) serverUpdatedAtMillis else fetchedAtMillis
        if (ageBaseMillis <= 0L) {
            return "Updates every 30 minutes"
        }
        val ageMillis = (nowMillis - ageBaseMillis).coerceAtLeast(0L)
        val ageText = "Updated ${formatLastUpdatedTime(ageBaseMillis, nowMillis)}"
        if (ageMillis >= GLOBAL_STATS_STALE_WARN_MILLIS) {
            return "$ageText — may be out of date"
        }
        return if (isOnline) {
            "$ageText · Updates every 30 minutes"
        } else {
            "Updates every 30 minutes · $ageText"
        }
    }

    fun formatLastUpdatedTime(
        fetchedAtMillis: Long,
        nowMillis: Long = System.currentTimeMillis()
    ): String {
        if (fetchedAtMillis <= 0L) return "recently"
        val diff = (nowMillis - fetchedAtMillis).coerceAtLeast(0L)
        return when {
            diff < 60_000L -> "just now"
            diff < 3_600_000L -> "${diff / 60_000L}m ago"
            diff < 86_400_000L -> "${diff / 3_600_000L}h ago"
            else -> SimpleDateFormat("dd MMM, h:mm a", Locale.US).format(Date(fetchedAtMillis))
        }
    }

    fun getCached(context: Context): GlobalCounterStats? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_HAS_VALUE, false)) return null
        val total = prefs.getLong(KEY_TOTAL_COUNT, 0L)
        val users = prefs.getLong(KEY_USER_COUNT, 0L)
        val fetchedAt = prefs.getLong(KEY_FETCHED_AT_MILLIS, 0L)
        if (total < 0L || users < 0L || fetchedAt <= 0L) return null
        val sentMilestones = prefs.getString(KEY_SENT_MILESTONES, null)
            ?.split(",")
            ?.mapNotNull { it.trim().toLongOrNull()?.takeIf { v -> v > 0L } }
            ?.distinct()
            ?.sorted()
            ?: emptyList()
        return GlobalCounterStats(
            totalCount = total,
            userCount = users,
            fetchedAtMillis = fetchedAt,
            sentMilestones = sentMilestones,
            // Fix 160 (Round 10 L3-P2-4): the server timestamp survives
            // a restart with the cached total — without it, a cold start
            // would show the age of the fetch, not the age of the total.
            // 0 for caches written before this field existed.
            serverUpdatedAtMillis = prefs.getLong(KEY_SERVER_UPDATED_AT_MILLIS, 0L).coerceAtLeast(0L)
        )
    }

    fun saveCached(context: Context, stats: GlobalCounterStats) {
        if (stats.totalCount < 0L || stats.userCount < 0L) return
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_HAS_VALUE, true)
            .putLong(KEY_TOTAL_COUNT, stats.totalCount)
            .putLong(KEY_USER_COUNT, stats.userCount)
            .putLong(KEY_FETCHED_AT_MILLIS, stats.fetchedAtMillis)
            .putLong(KEY_SERVER_UPDATED_AT_MILLIS, stats.serverUpdatedAtMillis.coerceAtLeast(0L))
            .putString(KEY_SENT_MILESTONES, stats.sentMilestones.distinct().sorted().joinToString(","))
            .apply()
    }

    fun clearCache(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
    }
}
