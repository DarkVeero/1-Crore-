package com.example.badges

import com.example.boundedDisplayTotal
import com.example.saturatingAddLong

import com.example.safeGetInt
import com.example.safeGetString

import android.content.Context
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.text.NumberFormat
import java.util.Locale

data class MilestoneBadge(
    val tier: Int,
    val threshold: Long,
    val shortLabel: String,
    val title: String,
    val subtitle: String
)

data class MilestoneBadgeProgress(
    val currentTotalCount: Long,
    val earnedCount: Int,
    val totalBadges: Int = MilestoneBadgeManager.TOTAL_BADGES,
    val celebratedTier: Int = 0,
    val latestEarnedBadge: MilestoneBadge? = null,
    val nextBadge: MilestoneBadge? = null,
    val remainingToNext: Long = MilestoneBadgeManager.BADGE_STEP,
    val progressToNextFraction: Float = 0f,
    val earnedTimestamps: Map<Int, Long> = emptyMap()
)

object MilestoneBadgeManager {
    const val BADGE_STEP = 50_000L
    const val TOTAL_BADGES = 200
    const val ONE_CRORE = 10_000_000L

    private const val PREFS_NAME = "one_crore_milestone_badges_prefs"

    private val _badgeUpdates = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val badgeUpdates: SharedFlow<String> = _badgeUpdates.asSharedFlow()

    val ALL_BADGES: List<MilestoneBadge> by lazy {
        (1..TOTAL_BADGES).map { tier ->
            val threshold = tier.toLong() * BADGE_STEP
            val label = formatBadgeLabel(threshold)
            MilestoneBadge(
                tier = tier,
                threshold = threshold,
                shortLabel = label,
                title = "$label Badge",
                subtitle = "${NumberFormat.getNumberInstance(Locale.US).format(threshold)} Durood Pak"
            )
        }
    }

    fun formatBadgeLabel(threshold: Long): String {
        return when {
            threshold >= ONE_CRORE -> "1 Crore"
            threshold >= 100_000L -> {
                val wholeLakhs = threshold / 100_000L
                val remainder = threshold % 100_000L
                if (remainder == 0L) "$wholeLakhs Lakh" else "$wholeLakhs.5 Lakh"
            }
            else -> "50K"
        }
    }

    fun formatCompactChipLabel(threshold: Long): String {
        return when {
            threshold >= ONE_CRORE -> "1Cr"
            threshold >= 100_000L -> {
                val wholeLakhs = threshold / 100_000L
                val remainder = threshold % 100_000L
                if (remainder == 0L) "${wholeLakhs}L" else "${wholeLakhs}.5L"
            }
            else -> "50K"
        }
    }

    fun tierForCount(mainDuroodTotalCount: Long): Int {
        if (mainDuroodTotalCount < BADGE_STEP) return 0
        return (mainDuroodTotalCount / BADGE_STEP).toInt().coerceIn(0, TOTAL_BADGES)
    }

    fun badgeForTier(tier: Int): MilestoneBadge? {
        if (tier !in 1..TOTAL_BADGES) return null
        return ALL_BADGES[tier - 1]
    }

    fun evaluatePureProgress(
        mainDuroodTotalCount: Long,
        persistedHighestEarnedTier: Int = 0,
        persistedCelebratedTier: Int = 0,
        earnedTimestamps: Map<Int, Long> = emptyMap(),
        nowMillis: Long = System.currentTimeMillis()
    ): MilestoneBadgeProgress {
        // Round 56 Area A F6: clamp the raw total to
        // the display bound — a corrupt Long.MAX rode
        // raw into currentTotalCount / badge UI.
        val safeTotal = boundedDisplayTotal(mainDuroodTotalCount)
        val liveTier = tierForCount(safeTotal)
        val latestBadge = badgeForTier(liveTier)
        val nextBadge = badgeForTier(liveTier + 1)
        val prevThreshold = liveTier.toLong() * BADGE_STEP
        val remaining = if (nextBadge == null) {
            0L
        } else {
            (nextBadge.threshold - safeTotal).coerceAtLeast(0L)
        }
        val fraction = if (nextBadge == null) {
            1f
        } else {
            val inBand = (safeTotal - prevThreshold).coerceIn(0L, BADGE_STEP)
            (inBand.toDouble() / BADGE_STEP.toDouble()).toFloat().coerceIn(0f, 1f)
        }
        return MilestoneBadgeProgress(
            currentTotalCount = safeTotal,
            earnedCount = liveTier,
            totalBadges = TOTAL_BADGES,
            celebratedTier = persistedCelebratedTier.coerceIn(0, TOTAL_BADGES),
            latestEarnedBadge = latestBadge,
            nextBadge = nextBadge,
            remainingToNext = remaining,
            progressToNextFraction = fraction,
            // Round 57 Area A F6: implausible
            // earned stamps (ancient / far-future
            // / Long.MAX) never reach the UI.
            earnedTimestamps = earnedTimestamps.filter {
                (tier, millis) ->
                tier in 1..liveTier &&
                    isPlausibleBadgeTimestamp(
                        millis, nowMillis
                    )
            }
        )
    }

    private fun safeUserKey(userId: String): String = userId.trim().ifBlank { "default" }
    private fun earnedTierKey(userId: String): String = "earned_tier_${safeUserKey(userId)}"
    private fun celebratedTierKey(userId: String): String = "celebrated_tier_${safeUserKey(userId)}"
    private fun timestampsKey(userId: String): String = "timestamps_${safeUserKey(userId)}"

    // Round 40 Area A F3: raw-length judge BEFORE
    // split. The app writes <= 200 tiers of
    // "tier:millis" (~3.6K chars); a corrupt mega
    // value was split on ';' and ':' whole on every
    // syncAndGetProgress emission (every tap).
    // Over-cap reads as empty and the next write
    // heals it bounded via encodeTimestamps.
    internal const val MAX_RAW_TIMESTAMPS_CHARS = 4_400

    // Round 57 Area A F6: a badge earned stamp
    // is plausible only in 2000-01-01..now+7d
    // (the ONE stamp range every other judge
    // uses). The old parse kept any millis > 0
    // — 1, a far-future stamp and Long.MAX all
    // rode into the badge UI and were re-saved
    // forever. Implausible entries reject at
    // parse; sync heals an earned tier's
    // missing stamp to now and writes the
    // cleaned map back once.
    internal const val MIN_BADGE_TIMESTAMP_MILLIS =
        946_684_800_000L
    internal const val BADGE_TIMESTAMP_FUTURE_ALLOWANCE_MILLIS =
        7L * 24L * 60L * 60L * 1000L

    // Round 59 Area A F6: plausible ceiling
    // 2100-01-01, like the heal bound — a
    // Long.MAX wall made Long.MAX plausible.
    internal const val MAX_BADGE_TIMESTAMP_MILLIS =
        4_102_444_800_000L

    internal fun isPlausibleBadgeTimestamp(
        millis: Long,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean =
        millis >= MIN_BADGE_TIMESTAMP_MILLIS &&
            millis <= minOf(
                saturatingAddLong(
                    nowMillis,
                    BADGE_TIMESTAMP_FUTURE_ALLOWANCE_MILLIS
                ),
                MAX_BADGE_TIMESTAMP_MILLIS
            )

    /** The stamp a heal lands: a legit caller
     *  [nowMillis] passes through; a corrupt one
     *  heals to the wall clock (never fabricated
     *  past the plausible range). Pure. */
    internal fun healedBadgeTimestamp(
        nowMillis: Long,
        wallMillis: Long = System.currentTimeMillis()
    ): Long = if (isPlausibleBadgeTimestamp(
            nowMillis, wallMillis
        )
    ) {
        nowMillis
    } else {
        // Round 59 Area A F6: wall fallback
        // caps at the ceiling (a MAX wall
        // landed a Long.MAX badge stamp).
        wallMillis.coerceIn(
            MIN_BADGE_TIMESTAMP_MILLIS,
            MAX_BADGE_TIMESTAMP_MILLIS
        )
    }

    internal fun parseTimestamps(
        raw: String?,
        nowMillis: Long = System.currentTimeMillis()
    ): MutableMap<Int, Long> {
        val result = mutableMapOf<Int, Long>()
        if (raw.isNullOrEmpty() ||
            raw.length > MAX_RAW_TIMESTAMPS_CHARS
        ) {
            return result
        }
        if (raw.isBlank()) return result
        // Round 60 Area A F6: Nd digits and
        // fullwidth colon/semicolon parse like
        // their ASCII twins — a stored
        // "١:١٧٦٧…؛٢:…" rejected whole and
        // sync overwrote the real earned
        // stamps with now.
        // Round 61 Area A F5: the Arabic
        // semicolon (U+061B), pipe, newline
        // and comma separate entries too, and
        // a GROUPED millis ("1:1,767,225,600,000")
        // preserves its stamp instead of
        // rejecting at toLongOrNull and being
        // overwritten with now. A comma is an
        // entry separator only when a tier
        // label follows it ("…,2:…"); inside
        // the millis it is grouping, judged
        // by the shared grouped judge (a
        // decimal-comma millis still rejects).
        val normalized =
            com.example.data.BackupCodec
                .normalizeNdDigits(raw)
                .replace('\uFF1A', ':')
                .replace('\uFF1B', ';')
                .replace('\u061B', ';')
                .replace('|', ';')
                .replace('\uFF5C', ';')
                .replace('\n', ';')
                .replace('\r', ';')
                // Round 62 Area A F7: bullet /
                // middot entry separators and
                // the ratio / small-colon
                // tier:millis twins parse like
                // ';' / ':' — a stored
                // "1\u2236...\u20222\uFE55..."
                // rejected whole and sync
                // overwrote the real stamps.
                .replace('\u2022', ';')
                .replace('\u00B7', ';')
                .replace('\u2023', ';')
                .replace('\u2236', ':')
                .replace('\uFE55', ':')
                .replace('\u02F8', ':')
                // Round 63 Area A F4: the
                // remaining colon twins
                // (presentation / modifier /
                // ꞉ / sof pasuq) and entry
                // separators (katakana /
                // halfwidth middot, hyphenation
                // point, bullet operator, dot
                // operator, hyphen bullet)
                // parse like ':' / ';' — a
                // stored stamp using one
                // rejected whole and sync
                // overwrote the real earned
                // stamps with now.
                .replace('\uFE13', ':')
                .replace('\u02D0', ':')
                .replace('\uA789', ':')
                .replace('\u05C3', ':')
                .replace('\u30FB', ';')
                .replace('\uFF65', ';')
                .replace('\u2027', ';')
                .replace('\u2219', ';')
                .replace('\u22C5', ';')
                .replace('\u2043', ';')
                // Round 64 Area A F10: the
                // remaining colon twins
                // (modifier letter / two-dot
                // punctuation / runic single
                // punctuation / Syriac
                // supralinear colon) parse
                // like ':'.
                .replace('\u02D1', ':')
                .replace('\u205A', ':')
                .replace('\u16EC', ':')
                .replace('\u0703', ':')
                // Arrow entry separators are
                // unambiguous, like ';'.
                .replace('\u2192', ';')
                .replace('\u2190', ';')
                .replace('\u2194', ';')
                .replace('\u21D2', ';')
                .replace('\u27A1', ';')
                // Unicode-space padding (NBSP /
                // em / ogham / ideographic and
                // kin — trim() misses NBSP)
                // folds to a plain space, so a
                // padded tier/millis part
                // trims and the entry-separator
                // lookahead below crosses it.
                .replace(
                    Regex(
                        "[\u00A0\u1680" +
                            "\u2000-\u200A\u202F" +
                            "\u205F\u3000]"
                    ),
                    " "
                )
                // Fullwidth / Arabic comma and
                // space separate entries only
                // when a tier label follows
                // (the ASCII-comma rule): inside
                // the millis they are grouping
                // and the grouped judge
                // preserves the stamp, while a
                // decimal-comma millis still
                // rejects there.
                .replace(
                    Regex(
                        // Round 63 Area A F4: the
                        // ideographic comma
                        // separates entries under
                        // the same tier-label
                        // lookahead.
                        "[,\\uFF0C\\u060C\\u3001 ]" +
                            "(?=\\s*[0-9]{1,3}\\s*:)"
                    ),
                    ";"
                )
                // Round 64 Area A F10: slash /
                // underscore / hyphen / dot /
                // tab and the dot-leader /
                // small-full-stop /
                // ideographic-full-stop /
                // Urdu-full-stop entry
                // separators separate ONLY
                // under the same tier-label
                // lookahead — inside the
                // millis, dot/underscore are
                // grouping (the grouped judge
                // preserves the stamp, a
                // decimal shape still
                // rejects there).
                .replace(
                    Regex(
                        "[/_\\-.\\t\\u2024" +
                            "\\uFE52\\u3002" +
                            "\\u06D4]" +
                            "(?=\\s*[0-9]{1,3}\\s*:)"
                    ),
                    ";"
                )
        normalized.split(';').forEach { entry ->
            val parts = entry.split(':')
            if (parts.size == 2) {
                // Round 59 Area A F6: padded
                // parts trim — "1: 1767... "
                // rejected at parse and sync
                // overwrote the real earned
                // stamp with now.
                val tier = parts[0].trim().toIntOrNull()
                val millis = com.example.data
                    .BackupCodec
                    .parseGroupedLongOrNull(
                        parts[1].trim()
                    )
                if (tier != null &&
                    tier in 1..TOTAL_BADGES &&
                    millis != null &&
                    isPlausibleBadgeTimestamp(
                        millis, nowMillis
                    )
                ) {
                    // Round 63 Area A F4: a
                    // duplicate tier keeps the
                    // EARLIEST stamp — the last
                    // copy won, so a re-saved /
                    // merged store moved the
                    // earned date later than the
                    // day the badge was earned.
                    val previous = result[tier]
                    if (previous == null ||
                        millis < previous
                    ) {
                        result[tier] = millis
                    }
                }
            }
        }
        return result
    }

    private fun encodeTimestamps(map: Map<Int, Long>): String {
        return map.entries
            .sortedBy { it.key }
            .joinToString(";") { "${it.key}:${it.value}" }
    }

    /**
     * Evaluates Main Durood lifetime progress directly from [mainDuroodTotalCount].
     * Badges unlock at each 50,000 threshold and lock again immediately if the total drops below.
     * Previously dismissed celebration tiers remain recorded so re-crossing a tier does not replay popups.
     */
    fun syncAndGetProgress(
        context: Context,
        userId: String,
        mainDuroodTotalCount: Long,
        nowMillis: Long = System.currentTimeMillis()
    ): MilestoneBadgeProgress {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val storedEarned = prefs.safeGetInt(earnedTierKey(userId), 0).coerceIn(0, TOTAL_BADGES)
        val storedCelebrated = prefs.safeGetInt(celebratedTierKey(userId), 0).coerceIn(0, TOTAL_BADGES)
        val rawTimestamps =
            prefs.safeGetString(timestampsKey(userId), null)
        val timestamps = parseTimestamps(
            rawTimestamps, nowMillis
        )

        val liveTier = tierForCount(
            boundedDisplayTotal(mainDuroodTotalCount)
        )
        timestamps.keys.removeAll { it > liveTier }
        // F6 heal: every earned tier carries a
        // plausible stamp — a tier whose stored
        // stamp rejected at parse (or was never
        // written) heals to now, not only tiers
        // crossed since the stored earned count.
        val healMillis = healedBadgeTimestamp(nowMillis)
        for (tier in 1..liveTier) {
            timestamps.putIfAbsent(tier, healMillis)
        }
        val encoded = encodeTimestamps(timestamps)
        if (liveTier != storedEarned ||
            encoded != (rawTimestamps ?: "")
        ) {
            prefs.edit()
                .putInt(earnedTierKey(userId), liveTier)
                .putString(timestampsKey(userId), encoded)
                .apply()
            _badgeUpdates.tryEmit(userId)
        }

        return evaluatePureProgress(
            mainDuroodTotalCount = mainDuroodTotalCount,
            persistedHighestEarnedTier = liveTier,
            persistedCelebratedTier = storedCelebrated,
            earnedTimestamps = timestamps.toMap(),
            nowMillis = nowMillis
        )
    }

    fun getPendingCelebrationBadge(
        context: Context,
        userId: String,
        mainDuroodTotalCount: Long,
        nowMillis: Long = System.currentTimeMillis()
    ): MilestoneBadge? {
        val progress = syncAndGetProgress(
            context = context,
            userId = userId,
            mainDuroodTotalCount = mainDuroodTotalCount,
            nowMillis = nowMillis
        )
        return if (progress.earnedCount > progress.celebratedTier) {
            badgeForTier(progress.celebratedTier + 1)
        } else {
            null
        }
    }

    fun markBadgeCelebrated(
        context: Context,
        userId: String,
        tier: Int
    ) {
        val clamped = tier.coerceIn(0, TOTAL_BADGES)
        if (clamped <= 0) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val currentCelebrated = prefs.safeGetInt(celebratedTierKey(userId), 0).coerceIn(0, TOTAL_BADGES)
        val nextCelebrated = maxOf(currentCelebrated, clamped)
        if (nextCelebrated != currentCelebrated) {
            prefs.edit()
                .putInt(celebratedTierKey(userId), nextCelebrated)
                .apply()
            _badgeUpdates.tryEmit(userId)
        }
    }

    fun clearUser(context: Context, userId: String) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .remove(earnedTierKey(userId))
            .remove(celebratedTierKey(userId))
            .remove(timestampsKey(userId))
            .apply()
        _badgeUpdates.tryEmit(userId)
    }

    fun resetForTest(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }
}
