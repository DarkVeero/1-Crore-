package com.example.data

import com.example.safeGetBoolean
import com.example.safeGetLong
import com.example.safeGetString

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
    // Round 9 Area A P3: bounds for a crafted/corrupt stats doc.
    // The aggregate only ever writes real sums; anything past
    // these caps is not a total this app may display or cache
    // (an unbounded Long also saturated from "1e30"-style
    // strings and a huge milestone list was iterated whole).
    internal const val MAX_GLOBAL_TOTAL_COUNT = 1_000_000_000_000L
    internal const val MAX_GLOBAL_USER_COUNT = 100_000_000L
    internal const val MAX_SENT_MILESTONES = 100
    private const val MAX_RAW_MILESTONE_ENTRIES = 1_000
    // Round 40 Area A F2: raw-length judges BEFORE any
    // trim/replace/split/parse. A real numeric string
    // is <= 13 digits (+ commas / "milestone_" prefix);
    // a corrupt mega cloud string was trimmed, comma-
    // stripped and parsed whole, and the cached
    // milestone string was split whole (millions of
    // tokens) before take(1000) on every cold start.
    // The cache writes <= 100 milestones of <= 13
    // digits + commas (~1,400 chars); anything past
    // the caps, or one entry past 32 chars, is corrupt
    // whole and reads as no milestones.
    internal const val MAX_RAW_NUMERIC_CHARS = 32
    internal const val MAX_CACHED_MILESTONES_RAW_CHARS = 1_400
    // Server clock may run ahead of the phone, but not by days:
    // a far-future updatedAtMillis would pin the subtitle at
    // "just now" forever and hide a dead aggregate.
    internal const val MAX_SERVER_UPDATED_AHEAD_MILLIS = 24L * 60L * 60L * 1000L
    // Round 10 Area A P3-6: a fetchedAt below this is not a fetch
    // time. Cache-source snapshots with no prior cache used to be
    // stamped fetchedAt=1 and SAVED — the poisoned timestamp then
    // drove the subtitle age and the server-updated bound, and
    // getCached happily returned it on every cold start.
    internal const val MIN_PLAUSIBLE_FETCHED_AT_MILLIS = 946_684_800_000L
    // Round 18 Area A P3-3: fetchedAt also has an UPPER
    // bound. A phone clock set into the future cached a
    // future fetchedAt; once the clock was corrected,
    // shouldAcceptStats rejected every real fetch as
    // "older" until that future stamp arrived — the
    // global total froze. A fetch stamp is this phone's
    // own clock at fetch time, so only a small skew
    // (clock nudged mid-fetch) is plausible.
    internal const val MAX_FETCHED_AT_AHEAD_MILLIS = 5L * 60L * 1000L

    internal fun isPlausibleFetchedAt(
        millis: Long,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean =
        millis >= MIN_PLAUSIBLE_FETCHED_AT_MILLIS &&
            millis <= nowMillis + MAX_FETCHED_AT_AHEAD_MILLIS

    /** A fetchedAt beyond the skew bound: clock-poisoned. */
    internal fun isFutureFetchedAt(
        millis: Long,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean =
        millis > nowMillis + MAX_FETCHED_AT_AHEAD_MILLIS

    internal fun boundedServerUpdatedAtMillis(
        rawMillis: Long,
        fetchedAtMillis: Long
    ): Long = rawMillis.takeIf {
        it > 0L && it <= fetchedAtMillis + MAX_SERVER_UPDATED_AHEAD_MILLIS
    } ?: 0L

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

    private fun parseNonNegativeLong(raw: Any?, maxValue: Long = Long.MAX_VALUE): Long? {
        val value = when (raw) {
            is Number -> {
                // A fractional/NaN/infinite Number is not a count;
                // toLong() would silently truncate or saturate it.
                val asDouble = raw.toDouble()
                if (!asDouble.isFinite() || asDouble % 1.0 != 0.0) return null
                raw.toLong()
            }
            is String -> {
                if (raw.length > MAX_RAW_NUMERIC_CHARS) {
                    return null
                }
                val cleaned = raw.trim().replace(",", "")
                cleaned.toLongOrNull() ?: cleaned.toDoubleOrNull()
                    ?.takeIf { it.isFinite() && it % 1.0 == 0.0 }
                    ?.toLong()
            }
            else -> null
        }
        return value?.takeIf { it in 0L..maxValue }
    }

    internal fun parseMilestoneList(raw: Any?): List<Long> {
        // Cap the RAW iteration too — a crafted doc must not make
        // the phone walk an unbounded list just to discard it.
        val items: List<*> = when (raw) {
            is Iterable<*> -> raw.take(MAX_RAW_MILESTONE_ENTRIES)
            is Array<*> -> raw.take(MAX_RAW_MILESTONE_ENTRIES)
            is Map<*, *> -> raw.entries.take(MAX_RAW_MILESTONE_ENTRIES)
                .filter { (_, v) -> !isExplicitFalseMilestoneValue(v) }
                .map { it.key }
            else -> emptyList<Any?>()
        }
        return items.mapNotNull { entry ->
            parseNonNegativeLong(
                when (entry) {
                    // F2: judge the raw entry length
                    // before trim/removePrefix/replace —
                    // an over-cap entry is dropped, never
                    // copied whole. (The numeric parse
                    // re-judges its own input too.)
                    is String -> entry.takeIf {
                        it.length <= MAX_RAW_NUMERIC_CHARS
                    }?.trim()
                        ?.removePrefix("milestone_")
                        ?.replace(",", "")
                    else -> entry
                },
                MAX_GLOBAL_TOTAL_COUNT
            )?.takeIf { it > 0L }
        }.distinct().sorted().take(MAX_SENT_MILESTONES)
    }

    /**
     * Round 55 Area A F4: first-VALID milestone
     * alias. The old first-non-null chain let a
     * malformed canonical value (a string / number /
     * junk-only list) parse to empty and shadow a
     * valid alias beside it — sent milestones read
     * as none and could re-announce. A candidate is
     * valid when it is a collection (iterable /
     * array / map, the shapes [parseMilestoneList]
     * accepts) that is either legitimately empty
     * or yields at least one real milestone; a
     * malformed candidate falls through to the next
     * alias. A legit EMPTY canonical list still
     * wins over a stale alias (empty-vs-stale is
     * ambiguous, and the canonical field is the
     * newer writer's word). Pure for tests.
     */
    /** Round 56 Area A F7: an explicit "not sent"
     *  map value — Boolean false, numeric zero, or
     *  the string forms. The old judge excluded
     *  only Boolean false / null, so {"100000": 0}
     *  or {"100000": "false"} read as SENT. A true /
     *  timestamp / other value still counts sent. */
    internal fun isExplicitFalseMilestoneValue(
        value: Any?
    ): Boolean = when (value) {
        null -> true
        is Boolean -> !value
        is Number -> value.toDouble() == 0.0
        is String -> value.trim().lowercase() in
            setOf("", "false", "0", "no")
        else -> false
    }

    internal fun parseMilestoneAliases(
        data: Map<String, Any?>
    ): List<Long> {
        for (key in listOf(
            "sentMilestones", "milestonesSent", "milestones"
        )) {
            val raw = data[key] ?: continue
            // Round 56 Area A F7: a string/number
            // canonical value is JUDGED, not skipped
            // sight-unseen — "100000" / 100000 /
            // "milestone_100000" / "100000,200000" is
            // a real sent set and wins; junk falls
            // through to the next alias like before.
            if (raw is String || raw is Number) {
                val parsed = parseMilestoneScalar(raw)
                if (parsed.isNotEmpty()) return parsed
                continue
            }
            val isCollection = raw is Iterable<*> ||
                raw is Array<*> || raw is Map<*, *>
            if (!isCollection) continue
            val parsed = parseMilestoneList(raw)
            if (parsed.isNotEmpty()) return parsed
            // Legit empty wins over a stale alias:
            // empty collection/array/map, an empty
            // non-Collection Iterable (the old judge
            // only knew Collection emptiness and fell
            // through), or a map whose every value is
            // explicit-false ({"100000": false} is a
            // deliberate "none sent", not malformed).
            val rawEmpty = when (raw) {
                is Collection<*> -> raw.isEmpty()
                is Array<*> -> raw.isEmpty()
                is Map<*, *> -> raw.isEmpty() ||
                    raw.values.all {
                        isExplicitFalseMilestoneValue(it)
                    }
                is Iterable<*> ->
                    !raw.iterator().hasNext()
                else -> false
            }
            if (rawEmpty) return emptyList()
            // Non-empty collection, zero valid entries:
            // malformed — fall through to the next alias.
        }
        return emptyList()
    }

    /** Scalar canonical milestone judge (F7). Bounded
     *  raw length first; comma list reuses the cached
     *  judge, single value the list-entry judge. */
    internal fun parseMilestoneScalar(
        raw: Any?
    ): List<Long> = when (raw) {
        is Number -> parseNonNegativeLong(
            raw, MAX_GLOBAL_TOTAL_COUNT
        )?.takeIf { it > 0L }?.let { listOf(it) }
            ?: emptyList()
        is String -> {
            if (raw.length > MAX_CACHED_MILESTONES_RAW_CHARS) {
                emptyList()
            } else {
                val trimmed = raw.trim()
                    .removePrefix("milestone_")
                if (trimmed.contains(",") &&
                    !trimmed.matches(
                        Regex("\\d{1,3}(,\\d{3})+")
                    )
                ) {
                    // Comma LIST ("100000,200000"); a
                    // thousands form ("1,000,000") is
                    // one milestone, judged below.
                    parseCachedMilestones(trimmed)
                } else {
                    parseMilestoneList(listOf(trimmed))
                }
            }
        }
        else -> emptyList()
    }

    fun parseGlobalStatsDocument(
        exists: Boolean,
        data: Map<String, Any?>?,
        fetchedAtMillis: Long
    ): GlobalCounterStats? {
        if (!exists || data == null) return null
        val totalCount = parseNonNegativeLong(
            data["totalCount"], MAX_GLOBAL_TOTAL_COUNT
        ) ?: return null
        val userCount = parseNonNegativeLong(
            data["userCount"], MAX_GLOBAL_USER_COUNT
        ) ?: return null
        val sentMilestones = parseMilestoneAliases(data)
        // Fix 160 (Round 10 L3-P2-4): the aggregate writes updatedAtMillis
        // on every hourly run; the app reads it so Home can show how old
        // the global total really is (see formatSubtitleLine).
        // P3-6: never manufacture a fetch time. An implausible
        // fetchedAt (cache snapshot, no prior cache) stays 0 =
        // unknown, and the server-updated bound is judged against
        // now instead of against the poison value.
        val plausibleFetchedAt = fetchedAtMillis
            .takeIf { isPlausibleFetchedAt(it) } ?: 0L
        val serverUpdatedAtMillis = boundedServerUpdatedAtMillis(
            parseNonNegativeLong(data["updatedAtMillis"]) ?: 0L,
            if (plausibleFetchedAt > 0L) {
                plausibleFetchedAt
            } else {
                System.currentTimeMillis()
            }
        )
        return GlobalCounterStats(
            totalCount = totalCount,
            userCount = userCount,
            fetchedAtMillis = plausibleFetchedAt,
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
        // Round 20 Area A P3-7: "1 users" grammar.
        return if (userCount == 1L) {
            "$formatted user"
        } else {
            "$formatted users"
        }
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
        // P3-7: a future stamp is not "Updated just now"
        // — show the actual date (clock moved back /
        // restored cache).
        if (fetchedAtMillis > nowMillis) {
            return SimpleDateFormat(
                "dd MMM, h:mm a", Locale.US
            ).format(Date(fetchedAtMillis))
        }
        val diff = nowMillis - fetchedAtMillis
        return when {
            diff < 60_000L -> "just now"
            diff < 3_600_000L -> "${diff / 60_000L}m ago"
            diff < 86_400_000L -> "${diff / 3_600_000L}h ago"
            else -> SimpleDateFormat("dd MMM, h:mm a", Locale.US).format(Date(fetchedAtMillis))
        }
    }

    /**
     * Round 14 Area A P3-4: monotonic acceptance — a stale
     * fetch (started before a listener update landed, its
     * fetchedAt stamped at fetch START) completing late
     * used to regress the displayed total and overwrite
     * the cache with the older copy. An incoming copy is
     * accepted only when it is not older than the current
     * one: fetchedAt must not go backwards, and the
     * server version must not go backwards regardless of
     * fetchedAt (Round 15 Area A P3-4). An unknown
     * fetchedAt (0, cache-source with no prior cache)
     * never replaces a known one.
     */
    internal fun shouldAcceptStats(
        current: GlobalCounterStats?,
        incoming: GlobalCounterStats,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean {
        // Round 18 Area A P3-3: a future-stamped incoming
        // copy never enters (it would poison acceptance
        // for every real fetch after the clock corrects),
        // and a future-stamped CURRENT copy is poisoned,
        // not authoritative — any non-future incoming
        // copy heals it, whatever the server versions say
        // (the poisoned copy's server stamp was bounded
        // against its future fetchedAt, so it cannot be
        // trusted either).
        if (isFutureFetchedAt(incoming.fetchedAtMillis, nowMillis)) {
            return false
        }
        if (current == null) return true
        if (isFutureFetchedAt(current.fetchedAtMillis, nowMillis)) {
            return true
        }
        // Round 15 Area A P3-4: the SERVER version is
        // monotonic regardless of fetchedAt. A fetch that
        // completed later but read an older doc (cache /
        // replica lag) used to regress the total because
        // only equal-fetchedAt copies compared server
        // versions. An unknown incoming version (0) never
        // replaces a known one either.
        if (current.serverUpdatedAtMillis > 0L &&
            incoming.serverUpdatedAtMillis <
                current.serverUpdatedAtMillis
        ) {
            return false
        }
        if (incoming.fetchedAtMillis < current.fetchedAtMillis) {
            return false
        }
        return true
    }

    // Round 17 Area A P3-7: serialize cache access. The
    // listener and a fetch save concurrently: saveCached's
    // shouldAccept check-then-write was not atomic, so an
    // older copy that passed the check against the old
    // cache could write AFTER a newer listener copy and
    // regress the total; getCached could also read a torn
    // mix of two writes. One lock for get/save/clear
    // (reentrant: saveCached reads via getCached).
    private val cacheLock = Any()

    fun getCached(context: Context): GlobalCounterStats? =
        synchronized(cacheLock) { getCachedLocked(context) }

    private fun getCachedLocked(context: Context): GlobalCounterStats? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.safeGetBoolean(KEY_HAS_VALUE, false)) return null
        val total = prefs.safeGetLong(KEY_TOTAL_COUNT, 0L)
        val users = prefs.safeGetLong(KEY_USER_COUNT, 0L)
        val fetchedAt = prefs.safeGetLong(KEY_FETCHED_AT_MILLIS, 0L)
        if (isFutureFetchedAt(fetchedAt)) {
            // Round 18 Area A P3-3: heal a clock-poisoned
            // cache — drop it whole so the next real fetch
            // saves cleanly instead of being judged
            // against a future stamp on every cold start.
            prefs.edit().clear().apply()
            return null
        }
        if (total !in 0L..MAX_GLOBAL_TOTAL_COUNT ||
            users !in 0L..MAX_GLOBAL_USER_COUNT ||
            !isPlausibleFetchedAt(fetchedAt)
        ) return null
        val sentMilestones = parseCachedMilestones(
            prefs.safeGetString(KEY_SENT_MILESTONES, null)
        )
        return GlobalCounterStats(
            totalCount = total,
            userCount = users,
            fetchedAtMillis = fetchedAt,
            sentMilestones = sentMilestones,
            // Fix 160 (Round 10 L3-P2-4): the server timestamp survives
            // a restart with the cached total — without it, a cold start
            // would show the age of the fetch, not the age of the total.
            // 0 for caches written before this field existed.
            serverUpdatedAtMillis = boundedServerUpdatedAtMillis(
                prefs.safeGetLong(KEY_SERVER_UPDATED_AT_MILLIS, 0L),
                fetchedAt
            )
        )
    }

    /**
     * Round 40 Area A F2: cached sent-milestones,
     * judged by RAW length before split. Over the raw
     * cap, or carrying one entry past the numeric cap,
     * the whole cached string is corrupt and reads as
     * empty (the next save rewrites it bounded) —
     * never split into millions of tokens first.
     * Pure for tests.
     */
    internal fun parseCachedMilestones(
        raw: String?
    ): List<Long> {
        if (raw.isNullOrEmpty() ||
            raw.length > MAX_CACHED_MILESTONES_RAW_CHARS
        ) {
            return emptyList()
        }
        val entries = raw.split(",")
        if (entries.any {
                it.length > MAX_RAW_NUMERIC_CHARS
            }
        ) {
            return emptyList()
        }
        return entries
            .take(MAX_RAW_MILESTONE_ENTRIES)
            .mapNotNull {
                it.trim().toLongOrNull()
                    ?.takeIf { v ->
                        v in 1L..MAX_GLOBAL_TOTAL_COUNT
                    }
            }
            .distinct()
            .sorted()
            .take(MAX_SENT_MILESTONES)
    }

    fun saveCached(context: Context, stats: GlobalCounterStats) =
        synchronized(cacheLock) { saveCachedLocked(context, stats) }

    private fun saveCachedLocked(context: Context, stats: GlobalCounterStats) {
        if (stats.totalCount !in 0L..MAX_GLOBAL_TOTAL_COUNT ||
            stats.userCount !in 0L..MAX_GLOBAL_USER_COUNT ||
            // P3-6: never persist an implausible fetch time.
            !isPlausibleFetchedAt(stats.fetchedAtMillis)
        ) return
        // Round 14 Area A P3-4: never persist a copy older
        // than the cached one (stale fetch landing after a
        // listener update regressed the cache too).
        if (!shouldAcceptStats(getCached(context), stats)) return
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_HAS_VALUE, true)
            .putLong(KEY_TOTAL_COUNT, stats.totalCount)
            .putLong(KEY_USER_COUNT, stats.userCount)
            .putLong(KEY_FETCHED_AT_MILLIS, stats.fetchedAtMillis)
            .putLong(
                KEY_SERVER_UPDATED_AT_MILLIS,
                boundedServerUpdatedAtMillis(
                    stats.serverUpdatedAtMillis, stats.fetchedAtMillis
                )
            )
            .putString(
                KEY_SENT_MILESTONES,
                stats.sentMilestones
                    .filter { it in 1L..MAX_GLOBAL_TOTAL_COUNT }
                    .distinct().sorted().take(MAX_SENT_MILESTONES)
                    .joinToString(",")
            )
            .apply()
    }

    fun clearCache(context: Context) = synchronized(cacheLock) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
    }
}
