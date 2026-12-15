package com.example

import java.time.LocalDate

/**
 * Round 37 Area A F1: one cap for user-facing error /
 * status detail text. Raw exception messages (SAF /
 * provider errors, BackupCodec require-messages that
 * embed a corrupt row's name/dateKey whole), persisted
 * sync error/warning strings (legacy or corrupt prefs
 * are unbounded), status messages fed from
 * `e.message`, and the update-download failure message
 * were all rendered whole — a mega-string filled the
 * Settings banner / Cloud Sync card / update dialog
 * and TalkBack spoke all of it. Every choke point now
 * caps through here: the prefix (the actual
 * instruction) is kept verbatim and an ellipsis marks
 * the cut, so a capped message never reads as a
 * different, complete instruction. 500 chars is far
 * past every real message the app composes itself
 * (sync warnings join a few ~180-char sentences).
 * Pure for tests.
 */
internal const val MAX_ERROR_DETAIL_CHARS = 500

/** Truncate to [maxChars] with an ellipsis, never
 *  splitting a surrogate pair (capUpdateText-style).
 *  Text at or under the cap is returned verbatim. */
internal fun capErrorDetailText(
    text: String,
    maxChars: Int = MAX_ERROR_DETAIL_CHARS
): String {
    if (text.length <= maxChars) return text
    var cut = text.take(maxChars - 1).trimEnd()
    if (cut.isNotEmpty() && cut.last().isHighSurrogate()) {
        cut = cut.dropLast(1).trimEnd()
    }
    return cut + "\u2026"
}

/**
 * [capErrorDetailText] for a nullable / possibly-blank
 * source: null or blank reads as no message. The
 * blank check is bounded to the first [maxChars]
 * chars — a legacy/corrupt value that is whitespace
 * for its whole visible cap is no message at all,
 * and scanning a mega-string of whitespace to find
 * text past the cap would defeat the bound (that
 * text could never be shown anyway).
 */
internal fun capErrorDetailTextOrNull(
    text: String?,
    maxChars: Int = MAX_ERROR_DETAIL_CHARS
): String? {
    if (text == null) return null
    if (text.take(maxChars).isBlank()) return null
    val capped = capErrorDetailText(text, maxChars)
    // Round 39 Area A F4: whitespace for the first
    // maxChars-1 chars with real text just past the
    // cut capped to a bare ellipsis — an assertive
    // error with no instruction in it. That reads
    // as no message, so callers show their generic
    // fallback instead.
    if (capped.removeSuffix("\u2026").isBlank()) {
        return null
    }
    return capped
}

/**
 * Round 38 Area A F2: suffix-aware composition. A
 * composed message whose DETAIL segment is already
 * capped at [MAX_ERROR_DETAIL_CHARS] still lost its
 * trailing safety sentence when the whole string was
 * capped again at the banner choke point (backup
 * export: prefix + 500-char cause + "your previous
 * backup was kept / may be damaged" — the kept-vs-
 * damaged distinction was cut whenever the cause ran
 * long; restore success: base + warning + the
 * group-failure suffix). Here the detail segment
 * alone absorbs the cut: it is capped to whatever
 * budget the fixed prefix and suffix leave, so the
 * suffix always survives whole and the total never
 * exceeds [maxChars]. Callers pass fixed prefix /
 * suffix strings far shorter than the cap; the
 * degenerate no-budget case caps prefix+suffix.
 * Pure for tests.
 */
internal fun composeCappedWithSuffix(
    prefix: String,
    detail: String,
    suffix: String,
    maxChars: Int = MAX_ERROR_DETAIL_CHARS
): String {
    val budget = maxChars - prefix.length - suffix.length
    if (budget <= 0) {
        return capErrorDetailText(prefix + suffix, maxChars)
    }
    return prefix + capErrorDetailText(detail, budget) + suffix
}

/**
 * Round 38 Area A F2: join a list of composed
 * warnings without truncating mid-list. Up to seven
 * sync warnings (~990 chars joined) were capped
 * whole at 500 on persist / read / banner, so the
 * later warnings vanished mid-sentence with no sign
 * anything was missing. Whole warnings are kept in
 * order while they fit beside a "+N more warning(s)"
 * summary; the summary itself is never cut. A single
 * warning that alone exceeds the cap (not reachable
 * from the current composed warnings, whose embedded
 * doc ids are bounded at the call site) is capped
 * detail-style with the summary preserved. Blank
 * entries read as absent. Pure for tests.
 */
internal fun joinWarningsCapped(
    warnings: List<String>,
    maxChars: Int = MAX_ERROR_DETAIL_CHARS
): String? {
    val clean = warnings.filter { it.isNotBlank() }
    if (clean.isEmpty()) return null
    val joined = clean.joinToString(" ")
    if (joined.length <= maxChars) return joined
    for (keep in clean.size - 1 downTo 1) {
        val summary = "+${clean.size - keep} more " +
            "warning(s) — please contact support."
        val candidate =
            clean.take(keep).joinToString(" ") + " " + summary
        if (candidate.length <= maxChars) return candidate
    }
    val summary = if (clean.size > 1) {
        " +${clean.size - 1} more warning(s) — " +
            "please contact support."
    } else {
        ""
    }
    return composeCappedWithSuffix(
        prefix = "",
        detail = clean.first(),
        suffix = summary,
        maxChars = maxChars
    )
}

/**
 * Round 40 Area A F6: bounded display/a11y text for
 * stored names. Writers cap profile/counter names at
 * 80 trimmed chars, but a corrupt Room row rendered,
 * spoke (TalkBack), uppercased and edited its mega
 * name whole on every recomposition. Display reads
 * through here: at/under the writer cap verbatim,
 * past it capped with an ellipsis (dateKey pattern,
 * Round 39 F1), blank-within-cap reads as the
 * fallback. The raw stored value / identity is
 * untouched — no DB rewrite; an edit dialog seeded
 * from this bounded text heals the row only when the
 * user actually saves. Pure for tests.
 */
internal const val MAX_DISPLAY_NAME_CHARS = 80

internal fun boundedNameForDisplay(
    raw: String?,
    fallback: String
): String =
    capErrorDetailTextOrNull(raw, MAX_DISPLAY_NAME_CHARS)
        ?: fallback

/**
 * Round 40 Area A F6: bounded testTag suffix for a
 * stored id (writers cap ids at 128; real ids are
 * 36-char UUIDs). A corrupt mega id rode whole into
 * semantics/testTags. Raw id stays the identity for
 * lookups/actions — only the tag is capped, with an
 * ellipsis marking the cut. Pure for tests.
 */
internal const val MAX_ID_TAG_CHARS = 40

internal fun boundedIdForTag(raw: String): String =
    capErrorDetailText(raw, MAX_ID_TAG_CHARS)

/**
 * Round 41 Area A F4: display clamps for corrupt
 * stored counts/targets. Writers cap a day/custom
 * count at MAX_COUNT (100M), a daily target at
 * ONE_CRORE (10M) and a custom target at MAX_COUNT,
 * but a corrupt Room row rendered raw — negative
 * today/total/pending, an Int.MAX/day target, a
 * Long.MAX custom count — on Home/Counter/Stats/
 * History and in the reminder tray. Display reads
 * clamp through here; the raw row is untouched
 * (no DB rewrite, sync logic still sees raw).
 * Constants mirror DuroodRepository.MAX_COUNT /
 * ONE_CRORE (kept local so this file stays
 * dependency-free). Pure for tests.
 */
internal const val MAX_DISPLAY_COUNT = 100_000_000L
internal const val MAX_DISPLAY_DAILY_TARGET = 10_000_000

// Round 44 Area A F6: sane all-time bound —
// MAX_BACKUP_DAYS (36,600) day rows at the per-day
// cap. A corrupt cached/SQL total rendered raw
// (Long.MAX on the widget) with only a lower
// clamp. Legit totals (<= 100 years of capped
// days, the backup limit) are unchanged.
internal const val MAX_DISPLAY_TOTAL =
    36_600L * MAX_DISPLAY_COUNT

/** Today / one day / custom current: 0..MAX_COUNT. */
internal fun boundedDisplayCount(raw: Long): Long =
    raw.coerceIn(0L, MAX_DISPLAY_COUNT)

/** All-time / pending total: 0..MAX_DISPLAY_TOTAL. */
internal fun boundedDisplayTotal(raw: Long): Long =
    raw.coerceIn(0L, MAX_DISPLAY_TOTAL)

/** Daily target: 1..ONE_CRORE. */
internal fun boundedDisplayDailyTarget(raw: Int): Int =
    raw.coerceIn(1, MAX_DISPLAY_DAILY_TARGET)

/** Custom-counter target: 1..MAX_COUNT. */
internal fun boundedDisplayCustomTarget(raw: Long): Long =
    raw.coerceIn(1L, MAX_DISPLAY_COUNT)

/**
 * Round 42 Area A F3: length-judged dateKey parse.
 * A corrupt mega dateKey was handed whole to
 * LocalDate.parse on every History label / grouping
 * / reveal. Real keys are exactly 10 chars
 * (YYYY-MM-DD); anything else reads unparseable
 * (null) and each caller keeps its existing
 * fallback. Pure for tests.
 */
internal fun parseDateKeyOrNull(raw: String?): LocalDate? {
    if (raw == null || raw.length != 10) return null
    return try {
        LocalDate.parse(raw)
    } catch (_: Exception) {
        null
    }
}

/**
 * Round 42 Area B N1/N2/N5: shared raw-length-first
 * judges for corrupt mega strings. Every writer caps
 * the real fields far below these bounds (names 80,
 * uids 128, codes 6, wire values ~21, date/week keys
 * 10/8), but parse / status / pending paths used to
 * trim / lowercase / isNotBlank-scan a mega value
 * WHOLE before any length check rejected it. The raw
 * length is judged first: at or under [maxRawChars]
 * the old trim/blank semantics run verbatim, so a
 * legit value and a padded-short value (padding
 * inside the bound) behave byte-identically; past
 * the bound the value is rejected / falls back
 * WITHOUT scanning it — text buried past mega
 * padding is never recovered, and a bounded prefix
 * is never aliased into a different valid value.
 * Pure for tests.
 */
internal const val MAX_PADDED_NAME_CHARS = 512
internal const val MAX_PADDED_ID_CHARS = 256
internal const val MAX_PADDED_WIRE_CHARS = 64

/** Trimmed value, or null when raw is past the bound. */
internal fun boundedTrimmedOrNull(
    raw: String?,
    maxRawChars: Int
): String? {
    if (raw == null || raw.length > maxRawChars) return null
    return raw.trim()
}

/**
 * The raw value verbatim when it is within the bound
 * and not blank; null otherwise (blank, or mega —
 * judged on length before any blank scan). Callers
 * keep their existing fallback; a legit padded name
 * rides verbatim exactly as the old takeIf did.
 */
internal fun boundedNonBlankOrNull(
    raw: String?,
    maxRawChars: Int = MAX_PADDED_NAME_CHARS
): String? {
    if (raw == null || raw.length > maxRawChars) return null
    return raw.takeIf { it.isNotBlank() }
}

/** Bounded blank judge: mega reads NOT blank (present
 *  corrupt bulk), never scanned whole. */
internal fun boundedIsBlank(raw: String?): Boolean =
    raw == null ||
        (raw.length <= MAX_PADDED_NAME_CHARS && raw.isBlank())

/**
 * A name for state/status composition: within the
 * padded bound the old trim-then-fallback runs
 * verbatim (legit <=80 and padded-short names
 * unchanged); a mega name caps through
 * [boundedNameForDisplay] (blank mega = fallback,
 * mega text = 80-char ellipsis form) instead of
 * being trim-copied whole into state. Pure.
 */
internal fun boundedTrimmedName(
    raw: String?,
    fallback: String
): String {
    if (raw == null) return fallback
    if (raw.length > MAX_PADDED_NAME_CHARS) {
        return boundedNameForDisplay(raw, fallback)
    }
    return raw.trim().ifBlank { fallback }
}
