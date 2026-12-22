package com.example.data

import com.example.safeGetBoolean
import com.example.safeGetLong
import com.example.safeGetString
import com.example.saturatingAddLong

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

    // Round 57 Area A F7: plausible-bound adds
    // saturate — now/fetchedAt near Long.MAX
    // wrapped the bound negative and every real
    // stamp read future/implausible.
    // Round 60 Area A F1: every bound here also
    // caps at the 2100 ceiling — a wall /
    // fetchedAt near Long.MAX saturated the
    // skew bound to Long.MAX, so a Long.MAX
    // fetchedAt/server stamp read plausible
    // (and Date/Instant formatting downstream
    // carried the poison).
    internal fun isPlausibleFetchedAt(
        millis: Long,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean =
        millis >= MIN_PLAUSIBLE_FETCHED_AT_MILLIS &&
            millis <= minOf(
                saturatingAddLong(
                    nowMillis, MAX_FETCHED_AT_AHEAD_MILLIS
                ),
                BackupCodec.MAX_PLAUSIBLE_MILLIS
            )

    /** A fetchedAt beyond the skew bound: clock-poisoned. */
    internal fun isFutureFetchedAt(
        millis: Long,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean =
        millis > minOf(
            saturatingAddLong(
                nowMillis, MAX_FETCHED_AT_AHEAD_MILLIS
            ),
            BackupCodec.MAX_PLAUSIBLE_MILLIS
        )

    internal fun boundedServerUpdatedAtMillis(
        rawMillis: Long,
        fetchedAtMillis: Long
    ): Long = rawMillis.takeIf {
        // Round 61 Area A F2: floor at 2000
        // like the fetchedAt judge — a raw
        // server stamp of 1 (or any pre-2000 /
        // below-zero value that slipped the
        // old > 0 test's neighbours) pinned
        // the subtitle age at decades and
        // read as a real aggregate write.
        // Below the floor reads unknown (0),
        // so the subtitle falls back to
        // fetchedAt exactly as for a missing
        // stamp.
        it >= MIN_PLAUSIBLE_FETCHED_AT_MILLIS &&
            it <= minOf(
            saturatingAddLong(
                fetchedAtMillis,
                MAX_SERVER_UPDATED_AHEAD_MILLIS
            ),
            BackupCodec.MAX_PLAUSIBLE_MILLIS
        )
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

    // Round 60 Area A F5: plain decimal /
    // exponent shape only for the double
    // fallback (see parseNonNegativeLong).
    private val EXPONENT_SHAPE = Regex(
        "[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)" +
            "(?:[eE][+-]?[0-9]+)?"
    )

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
                // Round 59 Area A F2: Nd digits
                // (and U+066C thousands) normalise
                // like the milestone judge — an
                // Nd totalCount/userCount rejected
                // the whole stats doc. ASCII
                // comma / 1e5 / fractional / NaN /
                // caps unchanged.
                val cleaned = BackupCodec
                    .normalizeNdDigits(raw.trim())
                // Round 60 Area A F5: grouped
                // judge first (malformed grouping
                // rejects; 1'000 / space / NBSP /
                // 1_000 / fullwidth comma read
                // like 1,000). The double fallback
                // keeps ONLY the plain decimal /
                // exponent shape ("1e5" guard) —
                // Double.parseDouble also accepts
                // the Java literal forms "100d" /
                // "100f" and hex float
                // "0x1.0p4", which invented a
                // total from a corrupt doc.
                BackupCodec.parseGroupedLongOrNull(
                    cleaned
                ) ?: cleaned.takeIf {
                    EXPONENT_SHAPE.matches(it)
                }?.toDoubleOrNull()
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
        return items.flatMap { entry ->
            when (entry) {
                // F2: judge the raw entry length
                // before trim/removePrefix/replace —
                // an over-cap entry is dropped, never
                // copied whole. (The numeric parse
                // re-judges its own input too.)
                is String -> {
                    val bounded = entry.takeIf {
                        it.length <= MAX_RAW_NUMERIC_CHARS
                    }?.trim()
                        ?.removePrefix("milestone_")
                    if (bounded == null) {
                        emptyList()
                    } else {
                        // Round 57 Area A F5: a comma
                        // entry is judged for the
                        // thousands-list ambiguity
                        // ("50,000,100,000" is two
                        // milestones, not 50000100000).
                        // Round 58 Area A F2: ONE comma
                        // fallback for both shapes —
                        // the scalar judge fell back to
                        // the plain-list (separator)
                        // reading while a list entry
                        // stripped commas as thousands,
                        // so "50,00" read [50] scalar
                        // but [5000] in a list (and
                        // "50,0000" [50] vs [500000]).
                        // A malformed grouping is a
                        // separator list, never an
                        // invented thousands value.
                        parseMilestoneCommaList(bounded)
                            ?: if (bounded.contains(",")) {
                                parseCachedMilestones(bounded)
                            } else {
                                listOfNotNull(
                                    parseNonNegativeLong(
                                        bounded,
                                        MAX_GLOBAL_TOTAL_COUNT
                                    )?.takeIf { it > 0L }
                                )
                            }
                    }
                }
                else -> listOfNotNull(
                    parseNonNegativeLong(
                        entry, MAX_GLOBAL_TOTAL_COUNT
                    )?.takeIf { it > 0L }
                )
            }
        }.distinct().sorted().take(MAX_SENT_MILESTONES)
    }

    /** Round 58 Area A F1: Nd digits (Arabic-Indic,
     *  fullwidth, ...) normalised to ASCII via
     *  [Character.digit]; null when any code point
     *  is not an Nd digit. Char.isDigit() is true
     *  for every Nd digit while toLong() is
     *  ASCII-only, so the segment judge passed
     *  "٥٠,٠٠٠" and the parse then threw
     *  NumberFormatException — uncaught on the
     *  snapshot-listener path, crashing on every
     *  snapshot. Pure. */
    private fun asciiNdDigitsOrNull(
        text: String
    ): String? {
        // Round 59 Area A F2: Nd ONLY, via the
        // shared normalise — Character.digit
        // also values No superscripts, so a
        // superscript segment read as a real
        // milestone. Anything the normalise
        // leaves non-ASCII-digit rejects.
        val normalized = BackupCodec
            .normalizeNdDigits(text)
        // A leading '+' is the ASCII parse's
        // accepted sign — keep it accepted.
        val digits = normalized.removePrefix("+")
        if (digits.isEmpty() ||
            digits.any { it !in '0'..'9' }
        ) {
            return null
        }
        return normalized
    }

    /**
     * Round 57 Area A F5: comma ambiguity judge.
     * "50,000,100,000" matched the thousands
     * regex whole and read as ONE milestone
     * 50000100000; it is a LIST of two
     * thousands-formatted milestones. Segments
     * partition into plain numbers and/or
     * thousands-grouped numbers (first group
     * 1-3 digits, no leading zero, then 3-digit
     * groups); the partition with the most
     * thousands-formatted numbers wins, then
     * the most numbers — so "1,000,000" stays
     * one milestone (no valid two-number
     * partition), "100,200" stays 100200, and
     * "50,000,100,000" reads [50000, 100000].
     * Null when the text is not comma-separated
     * digit segments at all (caller keeps its
     * existing fallback). Bounded: callers cap
     * the raw length first, a thousands number
     * spans at most 5 segments (13 digits).
     * Pure for tests.
     */
    internal fun parseMilestoneCommaList(
        text: String
    ): List<Long>? {
        if (!text.contains(",")) return null
        val segments = text.split(",").map {
            asciiNdDigitsOrNull(it.trim())
        }
        if (segments.size < 2 ||
            segments.any { segment ->
                segment.isNullOrEmpty() ||
                    segment.length > 13
            }
        ) {
            return null
        }
        @Suppress("UNCHECKED_CAST")
        val digitSegments = segments as List<String>
        val n = digitSegments.size
        // best[i] = (thousandsCount, totalCount,
        // firstValue, nextIndex) for segments[i..],
        // or null when no valid partition exists.
        val bestThousands = IntArray(n + 1) { -1 }
        val bestTotal = IntArray(n + 1)
        val bestValue = LongArray(n + 1)
        val bestNext = IntArray(n + 1) { n }
        bestThousands[n] = 0
        for (i in n - 1 downTo 0) {
            val segment = digitSegments[i]
            var chosenThousands = -1
            var chosenTotal = -1
            var chosenValue = 0L
            var chosenNext = n
            fun consider(
                thousands: Int,
                value: Long,
                next: Int
            ) {
                if (bestThousands[next] < 0) return
                val totalThousands =
                    thousands + bestThousands[next]
                val total = 1 + bestTotal[next]
                if (totalThousands > chosenThousands ||
                    (totalThousands == chosenThousands &&
                        total > chosenTotal)
                ) {
                    chosenThousands = totalThousands
                    chosenTotal = total
                    chosenValue = value
                    chosenNext = next
                }
            }
            // Plain single-segment number (a
            // leading-zero segment is a thousands
            // group, never a plain value).
            if (segment.length == 1 ||
                segment[0] != '0'
            ) {
                val value = segment.toLongOrNull()
                if (value != null &&
                    value in 1L..MAX_GLOBAL_TOTAL_COUNT) {
                    consider(0, value, i + 1)
                }
            }
            // Thousands-grouped number.
            if (segment.length in 1..3 &&
                segment[0] != '0'
            ) {
                var digits = segment
                var groups = 0
                while (i + groups + 1 < n &&
                    digitSegments[i + groups + 1].length == 3 &&
                    digits.length + 3 <= 13
                ) {
                    groups++
                    digits += digitSegments[i + groups]
                    val value = digits.toLongOrNull()
                    if (value != null && value in
                        1L..MAX_GLOBAL_TOTAL_COUNT
                    ) {
                        consider(1, value, i + groups + 1)
                    }
                }
            }
            // Round 62 Area A F3: lakh-grouped
            // number (first group 1-2, middle
            // groups exactly 2, last exactly 3)
            // — "1,00,000" / "10,00,000" fell
            // through to the plain-list judge
            // and read as [1] / [10], dropping
            // the real milestone. Counts as a
            // grouped number in the DP, so a
            // western multi list
            // ("50,000,100,000") and a lakh
            // multi list both partition whole.
            if (segment.length in 1..2 &&
                segment[0] != '0'
            ) {
                var digits = segment
                var groups = 0
                // Middle 2-digit groups, then
                // the closing 3-digit group.
                while (i + groups + 1 < n &&
                    digitSegments[i + groups + 1]
                        .length == 2 &&
                    digits.length + 5 <= 13
                ) {
                    groups++
                    digits += digitSegments[i + groups]
                    if (i + groups + 1 < n &&
                        digitSegments[i + groups + 1]
                            .length == 3
                    ) {
                        val value = (digits +
                            digitSegments[i + groups + 1])
                            .toLongOrNull()
                        if (value != null && value in
                            1L..MAX_GLOBAL_TOTAL_COUNT
                        ) {
                            consider(
                                1, value,
                                i + groups + 2
                            )
                        }
                    }
                }
                // No middle group: "1,000" shape
                // is already the western arm.
            }
            bestThousands[i] = chosenThousands
            bestTotal[i] = maxOf(chosenTotal, 0)
            bestValue[i] = chosenValue
            bestNext[i] = chosenNext
        }
        if (bestThousands[0] < 0) return null
        val values = mutableListOf<Long>()
        var index = 0
        while (index < n) {
            values += bestValue[index]
            index = bestNext[index]
        }
        return values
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
     *  timestamp / other value still counts sent.
     *  Round 57 Area A F3: NaN/Infinity (number or
     *  string) is not sent either, every zero
     *  string form ("0.0" / "00" / "-0") is false,
     *  and a mega string is judged on a bounded
     *  span window — the old trim().lowercase()
     *  copied/scanned it whole. */
    internal fun isExplicitFalseMilestoneValue(
        value: Any?
    ): Boolean = when (value) {
        null -> true
        is Boolean -> !value
        is Number -> {
            val asDouble = value.toDouble()
            !asDouble.isFinite() || asDouble == 0.0
        }
        is String -> {
            val span = boundedFalseValueSpan(value)
            if (span == null) {
                // Over the span cap / padding past
                // the window: not an EXPLICIT false
                // form, judged without scanning or
                // copying the mega value.
                false
            } else {
                // Round 59 Area A F4: trim Cf
                // format controls (ZWSP/ZWNJ/BOM)
                // and edge punctuation first —
                // "\u200Bfalse", "false." and
                // "(false)" read as SENT. Internal
                // punctuation ("n/a", "-0", "0.0")
                // is untouched.
                // Round 60 Area A F3: Cf format
                // controls strip ANYWHERE, not
                // only at the edges — an internal
                // one ("fal\u200Bse") read as SENT.
                // Locale.ROOT lowercase: a Turkish
                // default locale folded "DISABLED"
                // to a dotless-i form that matched
                // no status word.
                // Round 63 Area A F3: Cf / Mn /
                // tag (U+E0000-U+E0FFF, surrogate
                // pairs the Char filter missed)
                // strip ANYWHERE, and fullwidth
                // letters/punctuation fold to
                // ASCII — "fal\u0301se", a tag-
                // split "not sent" and the
                // fullwidth spelling all read as
                // SENT. Code-point loop.
                val normalized = buildString {
                    var idx = 0
                    while (idx < span.length) {
                        val cp = Character
                            .codePointAt(span, idx)
                        idx += Character.charCount(cp)
                        val type = Character.getType(cp)
                        if (type ==
                            Character.FORMAT.toInt() ||
                            type == Character
                                .NON_SPACING_MARK.toInt() ||
                            cp in 0xE0000..0xE0FFF
                        ) {
                            continue
                        }
                        appendCodePoint(
                            if (cp in 0xFF01..0xFF5E) {
                                cp - 0xFEE0
                            } else {
                                cp
                            }
                        )
                    }
                }
                    .lowercase(Locale.ROOT)
                    // Round 61 Area A F6: collapse
                    // whitespace runs — "never  sent"
                    // / "not\tsent" / "on  hold"
                    // (double-space paste) matched
                    // no phrase in the set below
                    // and read as SENT. A grouped
                    // number's single spaces ride
                    // through the collapse intact.
                    // Round 62 Area A F4: Unicode
                    // spaces (NBSP, em/en/ogham/
                    // ideographic and kin — Java
                    // \\s misses them) collapse
                    // like ASCII whitespace, and
                    // doubled snake/kebab joins
                    // ("never__sent") fold to the
                    // single form in the set.
                    .replace(
                        Regex(
                            "[\\s\\u00A0\\u1680" +
                                "\\u2000-\\u200A\\u202F" +
                                "\\u205F\\u3000]+"
                        ),
                        " "
                    )
                    .replace(Regex("_{2,}"), "_")
                    .replace(Regex("-{2,}"), "-")
                    .trim()
                    .trim { ch ->
                        ch in "()[]{}<>.,;:!?\"'\u00AB\u00BB"
                    }
                // Round 58 Area A F2: "off" /
                // "disabled" / "pending" / "none"
                // are explicit not-sent forms too,
                // and an Nd zero ("٠", "٠٠",
                // "٠.٠") is zero — digit-normalise
                // (Arabic decimal separator too)
                // before the numeric judge, which
                // is ASCII-only.
                // Round 59 Area A F4: code-point
                // Nd-only normalise (shared) — a
                // surrogate Nd zero (U+1D7CE /
                // U+104A0) was missed by the Char
                // loop and read as sent; a No
                // superscript zero is not zero.
                // Thousands separators drop like
                // every other numeric judge.
                // Round 60 Area A F5: grouping
                // separators drop only between
                // digits — ",0" / "0," is not a
                // zero form.
                val ndNormalized = BackupCodec
                    .normalizeNdDigits(normalized)
                val digitNormalized =
                    BackupCodec
                        .stripGroupingSeparatorsOrNull(
                            ndNormalized
                        ) ?: ndNormalized.replace(
                            Regex(
                                "(?<=[0-9])[, '\u2019" +
                                    "\u00A0\u202F_\uFF0C\t\u2009]" +
                                    "(?=[0-9])"
                            ),
                            ""
                        )
                normalized in setOf(
                    "", "false", "no", "nan",
                    "off", "disabled", "pending",
                    "none",
                    // Round 59 Area A F4: status
                    // forms align with the 58C
                    // manifest judge, plus the
                    // milestone spellings.
                    "hidden", "void", "revoked",
                    "expired", "suspended",
                    "frozen", "inactive",
                    "on_hold", "on-hold", "on hold",
                    "disable", "unsent",
                    "not sent", "not_sent",
                    "not-sent", "null", "n/a",
                    // Round 60 Area A F3: the
                    // remaining not-sent status
                    // words (snake/kebab twins
                    // where the phrase has one).
                    "cancelled", "canceled",
                    "deleted", "removed",
                    "failed", "queued", "draft",
                    "paused", "blocked",
                    "rejected", "archived",
                    "never sent", "never_sent",
                    "never-sent", "un-sent",
                    "un_sent",
                    // Round 61 Area A F6: the
                    // remaining not-sent status
                    // words — each read as SENT
                    // and could suppress a real
                    // re-announce judgement.
                    "withdrawn", "annulled",
                    "voided", "suppressed",
                    "muted", "stopped", "halted",
                    "terminated", "trashed",
                    "retired", "deprecated",
                    "obsolete", "shelved",
                    "parked", "locked", "banned",
                    // Round 62 Area A F4: the
                    // remaining not-sent words.
                    "aborted", "discarded",
                    "erased", "purged",
                    "unpublished", "not posted",
                    "not_posted", "not-posted",
                    "awaiting", "undelivered",
                    "bounced",
                    // Round 63 Area A F3: the
                    // remaining not-sent words
                    // (snake/kebab twins where
                    // the phrase has one).
                    "never posted", "never_posted",
                    "never-posted", "not delivered",
                    "not_delivered", "not-delivered",
                    "not yet sent", "not_yet_sent",
                    "not-yet-sent", "in progress",
                    "in_progress", "in-progress",
                    "scheduled", "processing",
                    "delivery failed",
                    "delivery_failed",
                    "delivery-failed", "returned",
                    "refused", "superseded",
                    "wiped",
                    // Round 64 Area A F2: the
                    // remaining not-sent words
                    // (snake/kebab twins where
                    // the phrase has one) — each
                    // read as SENT and could
                    // suppress a real announce.
                    "not yet delivered",
                    "not_yet_delivered",
                    "not-yet-delivered",
                    "yet to send", "yet_to_send",
                    "yet-to-send", "to be sent",
                    "to_be_sent", "to-be-sent",
                    "awaiting delivery",
                    "awaiting_delivery",
                    "awaiting-delivery",
                    "pending delivery",
                    "pending_delivery",
                    "pending-delivery",
                    "in queue", "in_queue",
                    "in-queue", "deactivated",
                    "offline", "unavailable",
                    "skipped", "dropped", "lost",
                    "stale", "invalid", "error",
                    "unknown", "coming soon",
                    "coming_soon", "coming-soon",
                    "inf", "+inf", "-inf",
                    "infinity", "+infinity",
                    "-infinity"
                ) || digitNormalized.toDoubleOrNull()
                    ?.let {
                        !it.isFinite() || it == 0.0
                    } == true
            }
        }
        else -> false
    }

    /** Trimmed span of a false-form candidate,
     *  bounded: padding is crossed only inside a
     *  4,096-char window at each end and the span
     *  itself caps at [MAX_RAW_NUMERIC_CHARS].
     *  Null = no explicit false form here. Pure. */
    private fun boundedFalseValueSpan(
        raw: String
    ): String? {
        // Round 63 Area A F3: padding is
        // Unicode spaces (NBSP / em / ogham /
        // ideographic and kin — Char
        // .isWhitespace misses NBSP and the
        // narrow spaces) plus Cf / Mn / tag
        // invisibles at the edges — a status
        // word padded with them never crossed
        // to its span and read as SENT. The
        // window bound is unchanged; the scan
        // is code-point based so a tag
        // surrogate pair crosses whole.
        fun isPadding(cp: Int): Boolean {
            val type = Character.getType(cp)
            return Character.isWhitespace(cp) ||
                Character.isSpaceChar(cp) ||
                type == Character.FORMAT.toInt() ||
                type ==
                Character.NON_SPACING_MARK.toInt() ||
                cp in 0xE0000..0xE0FFF
        }
        val window = 4_096
        var first = 0
        val firstLimit = minOf(raw.length, window)
        while (first < firstLimit) {
            val cp = Character.codePointAt(raw, first)
            if (!isPadding(cp)) break
            first += Character.charCount(cp)
        }
        if (first >= raw.length) return ""
        if (first >= firstLimit) return null
        var last = raw.length
        val lastLimit = maxOf(first, raw.length - window)
        while (last > lastLimit) {
            val cp = Character.codePointBefore(raw, last)
            if (!isPadding(cp)) break
            last -= Character.charCount(cp)
        }
        if (last <= first) return null
        if (last - first > MAX_RAW_NUMERIC_CHARS) {
            return null
        }
        return raw.substring(first, last)
    }

    internal fun parseMilestoneAliases(
        data: Map<String, Any?>
    ): List<Long> {
        for (key in listOf(
            "sentMilestones", "milestonesSent", "milestones",
            // Round 62 Area A F2: snake/kebab
            // twins of the canonical key.
            "sent_milestones", "sent-milestones",
            "milestones_sent", "milestones-sent",
            // Round 63 Area A F1:
            // announcedMilestones /
            // sent_milestone name the same set
            // (snake/kebab twins too).
            "announcedMilestones",
            "announced_milestones",
            "announced-milestones",
            "sent_milestone", "sent-milestone",
            // Round 64 Area A F1: singular
            // camel twins name the same set.
            "sentMilestone",
            "announcedMilestone",
            "announced_milestone",
            "announced-milestone"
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
            // Round 57 Area A F3: ONE bounded pass
            // per shape. The old judge parsed the
            // value, then judged emptiness with a
            // SECOND iterator() (a one-shot
            // Iterable threw, or read exhausted and
            // a junk-only iterable shadowed the
            // alias as legit-empty) and scanned
            // EVERY value of an unbounded map for
            // the all-false check. Legit empty
            // still wins over a stale alias; a
            // non-empty shape with zero valid
            // entries is malformed and falls
            // through.
            val parsed: List<Long>
            val rawEmpty: Boolean
            when (raw) {
                is Map<*, *> -> {
                    parsed = parseMilestoneList(raw)
                    rawEmpty = raw.isEmpty() ||
                        (raw.size <=
                            MAX_RAW_MILESTONE_ENTRIES &&
                            raw.values.all {
                                isExplicitFalseMilestoneValue(
                                    it
                                )
                            })
                }
                is Array<*> -> {
                    parsed = parseMilestoneList(raw)
                    rawEmpty = raw.isEmpty()
                }
                is Collection<*> -> {
                    parsed = parseMilestoneList(raw)
                    rawEmpty = raw.isEmpty()
                }
                is Iterable<*> -> {
                    // Materialise the bounded head
                    // ONCE; parse and emptiness both
                    // judge this list.
                    val items = raw.take(
                        MAX_RAW_MILESTONE_ENTRIES + 1
                    )
                    parsed = parseMilestoneList(items)
                    rawEmpty = items.isEmpty()
                }
                else -> continue
            }
            if (parsed.isNotEmpty()) return parsed
            if (rawEmpty) return emptyList()
        }
        return emptyList()
    }

    /** Scalar canonical milestone judge (F7). Bounded
     *  raw length first; a comma value goes through
     *  the ambiguity judge (F5) with the cached
     *  plain-list judge as fallback, a single value
     *  through the list-entry judge. */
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
                if (trimmed.contains(",")) {
                    (parseMilestoneCommaList(trimmed)
                        ?: parseCachedMilestones(trimmed))
                        .distinct().sorted()
                        .take(MAX_SENT_MILESTONES)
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
        // Round 62 Area A F2: snake/kebab
        // twins read too, first VALID wins —
        // a snake_case stats doc rejected
        // whole, and a malformed canonical
        // shadowed a good twin beside it.
        val totalCount = listOf(
            "totalCount", "total_count",
            "total-count",
            // Round 64 Area A F1: grand /
            // global / Durood total twins
            // (snake/kebab too), first
            // VALID wins like canonical.
            "grandTotal", "grand_total",
            "grand-total", "globalTotal",
            "global_total", "global-total",
            "totalDurood", "total_durood",
            "total-durood", "duroodCount",
            "durood_count", "durood-count"
        ).firstNotNullOfOrNull { key ->
            // Cluster A fix: zero is not a valid total —
            // a zeroed aggregate doc parsed whole and Home
            // showed "0 Durood / 0 users" (spec: never
            // show zero). Zero falls through to a positive
            // alias twin, else the doc reads as missing.
            parseNonNegativeLong(
                data[key], MAX_GLOBAL_TOTAL_COUNT
            )?.takeIf { it > 0L }
        } ?: return null
        val userCount = listOf(
            "userCount", "user_count",
            "user-count",
            // Round 63 Area A F1: totalUsers
            // names the same count.
            "totalUsers", "total_users",
            "total-users",
            // Round 64 Area A F1: users /
            // total-user / member count
            // twins (snake/kebab too).
            "usersCount", "users_count",
            "users-count", "totalUserCount",
            "total_user_count",
            "total-user-count", "memberCount",
            "member_count", "member-count"
        ).firstNotNullOfOrNull { key ->
            // Zero users beside a real total is the same
            // zeroed/corrupt doc — never show zero.
            parseNonNegativeLong(
                data[key], MAX_GLOBAL_USER_COUNT
            )?.takeIf { it > 0L }
        } ?: return null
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
        // Round 63 Area A F1: first BOUNDED-
        // valid updated alias wins — the old
        // first-parseable chain let an ancient
        // (1) or far-future canonical parse,
        // bound to unknown (0), and shadow a
        // good updated_at beside it, so the
        // subtitle fell back to fetch age and
        // hid a dead aggregate. updated_at /
        // updated-at name the same stamp.
        val updatedBoundBase =
            if (plausibleFetchedAt > 0L) {
                plausibleFetchedAt
            } else {
                System.currentTimeMillis()
            }
        val serverUpdatedAtMillis = listOf(
            "updatedAtMillis",
            "updated_at_millis",
            "updated-at-millis",
            "updated_at", "updated-at",
            // Round 64 Area A F1: updatedAt /
            // lastUpdatedAt / updated name
            // the same stamp (snake/kebab
            // twins too); a Firestore
            // Timestamp / Date value reads
            // as its millis, bounded-valid
            // first like canonical.
            "updatedAt", "lastUpdatedAt",
            "last_updated_at",
            "last-updated-at", "updated"
        ).firstNotNullOfOrNull { key ->
            val rawStamp = when (val raw = data[key]) {
                is com.google.firebase.Timestamp ->
                    raw.toDate().time
                is Date -> raw.time
                else -> parseNonNegativeLong(raw)
            }
            rawStamp?.let {
                boundedServerUpdatedAtMillis(
                    it, updatedBoundBase
                )
            }?.takeIf { it > 0L }
        } ?: 0L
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
                // Round 58 Area A F1: Nd entries
                // normalise like the comma judge
                // (the scalar fallback lands here).
                asciiNdDigitsOrNull(it.trim())
                    ?.toLongOrNull()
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
