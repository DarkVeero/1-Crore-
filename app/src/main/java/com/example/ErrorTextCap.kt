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

/**
 * Round 55 Area A F2: ONE invisible predicate for
 * NAMES (display, writer clean, backup span, heal).
 * A Cn/Cf/RLO-only name is not blank, so every name
 * judge accepted it: it rendered/spoke as nothing,
 * shadowed the fallback, and an embedded RLO
 * reordered the displayed name (spoof). The strip
 * removes bidi embeds/overrides/isolates
 * (U+202A-U+202E, U+2066-U+2069 — all Cf), every
 * other Cf, Cn (unassigned) and lone surrogates /
 * controls generally. Narrow exception: ZWNJ/ZWJ
 * (U+200C/U+200D) are load-bearing inside a real
 * Urdu name and emoji sequences, so they stay when
 * a speakable base character is present; at the
 * edges, or alone, they strip like the rest. This
 * is deliberately narrower than the announcement
 * label strip, which removes ZWNJ/ZWJ too. Pure.
 */
internal fun isInvisibleNameCodePoint(cp: Int): Boolean {
    if (cp == 0x200C || cp == 0x200D) return false
    val type = Character.getType(cp)
    // Round 56 Area A F3: align with the announcement
    // label predicate (isInvisibleFormatCodePoint) for
    // the non-Cf invisibles — grapheme joiner U+034F,
    // Mongolian FVS U+180B-U+180D, Arabic honorific
    // marks U+0610-U+0615, variation selectors
    // U+FE00-U+FE0F / U+E0100-U+E01EF, Hangul fillers
    // and the specials U+FFF0-U+FFFC are Mn/Lo/So, so
    // the Cf/Cn/Cs/Cc classes alone let an embedded
    // one ride a real name (and a filler/FFFC-only
    // name read speakable). Legit airaab on a real
    // base (U+064B-U+065F, U+0670 — none of them in
    // the ranges above) stays; only the honorific
    // marks strip. ZWNJ/ZWJ stay the one deliberate
    // difference from the announcement strip.
    // Round 58 Area A F3: private-use (Co) is
    // invisible IN A NAME — a Co-only name
    // persisted blank-ish and shadowed the
    // fallback. NAME predicate only: labels
    // keep Co (icon fonts, owner decision;
    // stripUrlFormatControls untouched).
    return type == Character.FORMAT.toInt() ||
        type == Character.PRIVATE_USE.toInt() ||
        type == Character.UNASSIGNED.toInt() ||
        type == Character.SURROGATE.toInt() ||
        type == Character.CONTROL.toInt() ||
        cp == 0x034F || cp == 0x115F || cp == 0x1160 ||
        cp == 0x3164 || cp == 0xFFA0 || cp == 0x2065 ||
        // Round 57 Area A F1: Mongolian FVS4
        // U+180F and Khmer inherent vowels
        // U+17B4/U+17B5 are Mn like the FVS
        // kin — embedded in a real name they
        // rendered as nothing and rode through
        // both this strip and the announcement
        // label strip. ONE class, both judges.
        cp in 0x180B..0x180D || cp == 0x180F ||
        cp in 0x17B4..0x17B5 ||
        cp in 0x0610..0x0615 ||
        cp in 0xFE00..0xFE0F ||
        cp in 0xFFF0..0xFFFC ||
        cp in 0xE0100..0xE01EF ||
        cp in 0xE0000..0xE0FFF
}

/** Round 62 Area A F8: the Mn/filler invisible
 *  class (grapheme joiner U+034F, variation
 *  selectors U+FE0F kin, Mongolian FVS U+180B,
 *  Arabic honorifics U+0610, tag selectors
 *  U+E0100, Hangul filler U+115F, object
 *  replacement U+FFFC, lone surrogates). These
 *  strip like the rest of the invisible class,
 *  but BETWEEN two letters/digits they are a
 *  word boundary — stripping joined the words
 *  ("Ali\u034FRza" read "AliRza"), the Round 61
 *  Cf class twin. At an edge or beside a space
 *  they strip plain, so an honorific after a
 *  name and a variation selector on an emoji
 *  leave no padding. Airaab is NOT in this
 *  class and rides its base; ZWNJ/ZWJ stay
 *  preserved internal (the guard). Pure. */
internal fun isBoundaryInvisibleNameCodePoint(
    cp: Int
): Boolean =
    Character.getType(cp) ==
        Character.SURROGATE.toInt() ||
        cp == 0x034F || cp == 0x115F ||
        cp == 0x1160 || cp == 0x3164 ||
        cp == 0xFFA0 ||
        cp in 0x180B..0x180D || cp == 0x180F ||
        cp in 0x17B4..0x17B5 ||
        cp in 0x0610..0x0615 ||
        cp in 0xFE00..0xFE0F ||
        cp in 0xFFF0..0xFFFC ||
        cp in 0xE0100..0xE01EF ||
        // Round 63 Area A F7: the whole tag
        // plane U+E0000-U+E0FFF is boundary
        // class, not only its variation-
        // selector subset — "Ali<tag>Rza"
        // stripped and joined the words.
        cp in 0xE0000..0xE0FFF

/** A code point that makes a name speakable: not
 *  whitespace, not invisible, not a joiner, and
 *  not a combining mark standing alone (a mark-only
 *  name renders as nothing; marks on a real base
 *  stay through [stripInvisibleNameChars]). */
internal fun isSpeakableNameCodePoint(cp: Int): Boolean {
    if (cp == 0x200C || cp == 0x200D) return false
    // Round 60 Area A F7: tatweel (U+0640)
    // alone is not a name — it is Lm by
    // class, so a tatweel-only name read
    // speakable and shadowed the fallback.
    // Embedded tatweel on a real base stays
    // through the strip, like airaab.
    if (cp == 0x0640) return false
    if (isInvisibleNameCodePoint(cp)) return false
    if (Character.isWhitespace(cp) ||
        Character.isSpaceChar(cp)
    ) {
        return false
    }
    // Round 56 Area A F3: a spacing mark (Mc) alone,
    // like Mn/Me alone, is not a name — it renders on
    // a dotted circle / as nothing and shadowed the
    // fallback. Embedded Mc (a Devanagari vowel sign
    // on a real base) is NOT invisible and stays
    // through the strip; only the speakable judge
    // excludes it. Braille blank U+2800 likewise:
    // blank-only reads empty, embedded it keeps its
    // blank width like a space.
    if (cp == 0x2800) return false
    val type = Character.getType(cp)
    return type != Character.NON_SPACING_MARK.toInt() &&
        type != Character.ENCLOSING_MARK.toInt() &&
        type != Character.COMBINING_SPACING_MARK.toInt()
}

/** Index of the first speakable code point within
 *  the first [limit] chars, or -1. Bounded scan:
 *  padding/invisibles past the limit are never
 *  crossed to recover buried text. Pure. */
internal fun firstSpeakableNameIndex(
    text: String,
    limit: Int = text.length
): Int {
    val bound = minOf(text.length, limit)
    var i = 0
    while (i < bound) {
        val cp = Character.codePointAt(text, i)
        if (isSpeakableNameCodePoint(cp)) return i
        i += Character.charCount(cp)
    }
    return -1
}

/**
 * Strip the invisible name class (see
 * [isInvisibleNameCodePoint]). No speakable base
 * at all reads as empty, so every caller falls
 * back / drops / heals instead of accepting an
 * invisible name. Internal ZWNJ/ZWJ beside a real
 * base are preserved; edge joiners are trimmed.
 * Callers bound the input length first. Pure.
 */
internal fun stripInvisibleNameChars(text: String): String {
    if (firstSpeakableNameIndex(text) < 0) return ""
    val out = StringBuilder(text.length)
    // Round 59 Area A F5: positions of spaces
    // CONVERTED from whitespace controls /
    // Zl/Zp, so runs collapse and converted
    // edge space trims — while a plain typed
    // space (padding included) rides verbatim
    // exactly as before.
    val converted = mutableSetOf<Int>()
    // Cluster A fix: a combining mark whose only
    // preceding neighbour was a stripped invisible
    // and which has no base after it is an orphan
    // at the edge ("Ali<034F><064B>" kept the tanwin
    // riding nothing). Track the previous code
    // point's invisibility to drop exactly that run;
    // airaab on a real base, and a mark before a
    // next base, ride verbatim as before.
    var prevWasInvisible = false
    var i = 0
    while (i < text.length) {
        val cp = Character.codePointAt(text, i)
        val len = Character.charCount(cp)
        // Round 60 Area A F7: EVERY Cc
        // control space-converts, not only
        // the whitespace ones — the remaining
        // Cc (BEL, BS, ESC, DEL, the C1
        // range) stripped and JOINED the
        // words ("Ali\u0007Rza" read
        // "AliRza").
        // Round 61 Area A F8: the embedded
        // invisible class space-converts the
        // same way — Cf (ZWSP, BOM, soft
        // hyphen, word joiner, RLO and kin;
        // ZWNJ/ZWJ are not invisible here and
        // stay), private-use (Co) and
        // unassigned (Cn) stripped and JOINED
        // the words ("Ali\u200BRza" /
        // "Ali\u202ERza" / "Ali\uE000Rza" all
        // read "AliRza"). The converted-space
        // collapse below trims edge runs and
        // folds runs to one space, so an
        // edge or doubled invisible leaves no
        // padding. Marks on a real base
        // (airaab, variation selectors,
        // honorifics — Mn, not in this class)
        // still strip/ride exactly as before.
        // Round 63 Area A F7: the previous
        // base judges by code point, past
        // any combining marks riding it —
        // the old last-Char test missed a
        // supplementary letter (low
        // surrogate is not letterOrDigit)
        // and a base carrying airaab
        // ("Ali<airaab><invisible>Rza"
        // joined), so no boundary space
        // landed either way.
        val prevBaseIsLetterOrDigit = run {
            var end = out.length
            var result = false
            while (end > 0) {
                val prevCp =
                    Character.codePointBefore(out, end)
                val prevType =
                    Character.getType(prevCp)
                if (prevType == Character
                        .NON_SPACING_MARK.toInt() ||
                    prevType == Character
                        .ENCLOSING_MARK.toInt() ||
                    prevType == Character
                        .COMBINING_SPACING_MARK.toInt()
                ) {
                    end -= Character.charCount(prevCp)
                    continue
                }
                result = Character
                    .isLetterOrDigit(prevCp)
                break
            }
            result
        }
        // Round 64 Area A F11: the NEXT
        // base judges past any combining
        // marks (airaab) and further
        // boundary invisibles riding
        // before it, like the previous
        // base above — "Ali<invisible>
        // <airaab>Rza" joined the words
        // because the immediate next
        // code point was a mark, not a
        // letter. A mark/invisible run
        // with no letter/digit after it
        // (edge / space next) still
        // strips plain.
        val nextBaseIsLetterOrDigit = run {
            var idx = i + len
            var result = false
            while (idx < text.length) {
                val nextCp =
                    Character.codePointAt(text, idx)
                val nextType =
                    Character.getType(nextCp)
                if (nextType == Character
                        .NON_SPACING_MARK.toInt() ||
                    nextType == Character
                        .ENCLOSING_MARK.toInt() ||
                    nextType == Character
                        .COMBINING_SPACING_MARK
                        .toInt() ||
                    isBoundaryInvisibleNameCodePoint(
                        nextCp
                    )
                ) {
                    idx += Character.charCount(nextCp)
                    continue
                }
                result = Character
                    .isLetterOrDigit(nextCp)
                break
            }
            result
        }
        val cpType = Character.getType(cp)
        val isCombiningMark =
            cpType == Character.NON_SPACING_MARK.toInt() ||
                cpType == Character.ENCLOSING_MARK.toInt() ||
                cpType ==
                Character.COMBINING_SPACING_MARK.toInt()
        val dropOrphanEdgeMark = isCombiningMark &&
            !isInvisibleNameCodePoint(cp) &&
            prevWasInvisible &&
            !nextBaseIsLetterOrDigit
        if (dropOrphanEdgeMark) {
            // Orphan tanwin/airaab at the edge after a
            // stripped invisible: drop, append nothing.
        } else if (isBoundaryInvisibleNameCodePoint(cp) &&
            out.isNotEmpty() &&
            prevBaseIsLetterOrDigit &&
            nextBaseIsLetterOrDigit
        ) {
            // Round 62 Area A F8: boundary
            // space-convert (see the predicate).
            converted += out.length
            out.append(' ')
        } else if (cp == 0x2028 || cp == 0x2029 ||
            Character.getType(cp) ==
                Character.CONTROL.toInt() ||
            (cp != 0x200C && cp != 0x200D &&
                Character.getType(cp) ==
                Character.FORMAT.toInt()) ||
            Character.getType(cp) ==
                Character.PRIVATE_USE.toInt() ||
            Character.getType(cp) ==
                Character.UNASSIGNED.toInt()
        ) {
            // Round 58 Area A F3: Zl/Zp line /
            // paragraph separators space-convert
            // (owner-decision strip-vs-space:
            // space chosen — it preserves the
            // word boundary, "Ali\u2028Rza" reads
            // "Ali Rza", never "AliRza").
            // Round 59 Area A F5: the whitespace
            // CONTROLS (tab / LF / VT / FF / CR /
            // NEL) join them — they stripped as
            // Cc and joined the words
            // ("Ali\nRza" read "AliRza"), and a
            // trailing separator left a trailing
            // space in the display name.
            converted += out.length
            out.append(' ')
        } else if (!isInvisibleNameCodePoint(cp)) {
            out.append(text, i, i + len)
        }
        prevWasInvisible = isInvisibleNameCodePoint(cp) ||
            dropOrphanEdgeMark
        i += len
    }
    // Collapse any space run that contains a
    // converted space to one space; trim a
    // converted run at either edge whole.
    // Pure typed-space runs are untouched.
    val collapsed = StringBuilder(out.length)
    var j = 0
    while (j < out.length) {
        if (out[j] != ' ') {
            collapsed.append(out[j])
            j++
            continue
        }
        var runEnd = j
        var hasConverted = false
        while (runEnd < out.length &&
            out[runEnd] == ' '
        ) {
            if (runEnd in converted) {
                hasConverted = true
            }
            runEnd++
        }
        when {
            !hasConverted ->
                collapsed.append(out, j, runEnd)
            j == 0 || runEnd == out.length -> Unit
            else -> collapsed.append(' ')
        }
        j = runEnd
    }
    var start = 0
    var end = collapsed.length
    while (start < end &&
        (collapsed[start] == '\u200C' ||
            collapsed[start] == '\u200D')
    ) {
        start++
    }
    while (end > start &&
        (collapsed[end - 1] == '\u200C' ||
            collapsed[end - 1] == '\u200D')
    ) {
        end--
    }
    return collapsed.substring(start, end)
}

/**
 * Round 56 Area A F4: strip-then-cap window. The
 * old judges cut an 80/160/512-char window FIRST
 * and stripped inside it, so embedded invisibles
 * ate the window and truncated the real name
 * behind them (a 3-letter name after 100 RLOs
 * cleaned to 1 letter; backup refused it whole).
 * Now a bounded LARGER window is stripped first
 * and the cap judges the stripped core. The first
 * speakable char must sit inside the window (a
 * mega pad is still never scanned whole) and the
 * stripped window is the same bound past it, so
 * total work stays ~2 windows. Pure.
 */
internal const val MAX_NAME_STRIP_WINDOW_CHARS = 4_096

/** Stripped name core from the bounded window, or
 *  null when no speakable char sits inside it.
 *  Uncapped (<= window): callers cap, ellipsis-cap
 *  or refuse over-cap by their own contract. */
internal fun boundedStrippedNameCore(raw: String): String? {
    val first = firstSpeakableNameIndex(
        raw, MAX_NAME_STRIP_WINDOW_CHARS
    )
    if (first < 0) return null
    val window = raw.substring(
        first,
        minOf(raw.length, first + MAX_NAME_STRIP_WINDOW_CHARS)
    )
    return stripInvisibleNameChars(window).trimEnd()
        .ifBlank { null }
}

/** Any speakable code point at/after [fromIndex]?
 *  No copy; early-exits on the first one. Pure. */
internal fun hasSpeakableNameFrom(
    text: String,
    fromIndex: Int
): Boolean {
    var i = fromIndex.coerceIn(0, text.length)
    while (i < text.length) {
        val cp = Character.codePointAt(text, i)
        if (isSpeakableNameCodePoint(cp)) return true
        i += Character.charCount(cp)
    }
    return false
}

/** Writer-clean name: stripped core capped at
 *  [maxChars] surrogate-safe, trimmed again (the
 *  cut can expose a trailing space/joiner). Null =
 *  invisible/blank-only: the caller falls back or
 *  rejects honestly, never stores it. Pure. */
internal fun boundedCleanedNameOrNull(
    raw: String?,
    maxChars: Int = MAX_DISPLAY_NAME_CHARS
): String? {
    if (raw == null) return null
    val core = boundedStrippedNameCore(raw) ?: return null
    var capped = core.take(maxChars)
    if (capped.isNotEmpty() &&
        capped.last().isHighSurrogate()
    ) {
        capped = capped.dropLast(1)
    }
    return stripInvisibleNameChars(capped.trimEnd())
        .ifBlank { null }
}

internal fun boundedNameForDisplay(
    raw: String?,
    fallback: String
): String {
    if (raw == null) return fallback
    if (raw.length <= MAX_DISPLAY_NAME_CHARS) {
        // Short name verbatim apart from the invisible
        // strip (padding included, as before); an
        // invisible/mark/filler-only name falls back.
        return stripInvisibleNameChars(raw)
            .ifBlank { fallback }
    }
    // F4: strip the larger bounded window first,
    // then cap the real core at 80 — embedded
    // invisibles no longer eat the display window.
    val core = boundedStrippedNameCore(raw)
        ?: return fallback
    if (core.length <= MAX_DISPLAY_NAME_CHARS) return core
    return capErrorDetailText(core, MAX_DISPLAY_NAME_CHARS)
}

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

/** Round 56 Area A F6: saturating add for optimistic
 *  shown counts — a corrupt base near Long.MAX plus
 *  the tap delta wrapped negative and the maxOf
 *  against persisted hid the tap / showed nonsense.
 *  Saturates at the Long ends; callers clamp to
 *  their display bound after. Pure. */
internal fun saturatingAddLong(a: Long, b: Long): Long =
    when {
        b > 0L && a > Long.MAX_VALUE - b -> Long.MAX_VALUE
        b < 0L && a < Long.MIN_VALUE - b -> Long.MIN_VALUE
        else -> a + b
    }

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
    if (raw == null) return null
    if (raw.length > maxRawChars) {
        // Round 56 Area A F4: past the padded bound
        // the larger strip window still recovers a
        // real name behind padding/invisibles
        // (capped at the writer cap); a mega blank /
        // invisible-only value reads absent.
        return boundedCleanedNameOrNull(raw)
    }
    // Round 55 Area A F2: name judge — an invisible-
    // only value reads absent (the fallback beside
    // it wins), embedded invisibles strip, a legit
    // padded name still rides verbatim.
    return stripInvisibleNameChars(raw)
        .takeIf { it.isNotBlank() }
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
    // Round 55 Area A F2: invisible-only reads as
    // the fallback, embedded invisibles strip.
    return stripInvisibleNameChars(raw).trim()
        .ifBlank { fallback }
}
