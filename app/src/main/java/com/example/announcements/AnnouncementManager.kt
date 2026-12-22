package com.example.announcements

import android.content.Context
import android.content.SharedPreferences
import com.example.safeGetBoolean
import com.example.safeGetInt
import com.example.preserveCorruptRaw
import com.example.CORRUPT_RAW_SUFFIX
import android.os.SystemClock
import com.example.BuildConfig
import com.example.qa.truncateSurrogateSafe
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Date
import java.util.Locale

// Round 3 Area C (P2): ONE lock for every announcement store's
// read-modify-write. Schedule / frequency / history / milestone /
// retry stores each did get-then-put on SharedPreferences from
// several threads (FCM service, dispatcher alarm, ViewModel,
// workers) with no synchronisation, so two overlapping RMWs lost
// one update (a pending edit, a dispatched mark, a tombstone).
// Every RMW in those stores now runs under this single monitor;
// synchronized is reentrant, so nested store calls are safe.
internal object AnnouncementStoreLock {
    // @PublishedApi: the inline withLock body is copied to call
    // sites in other files, so the monitor must be visible there.
    @PublishedApi
    internal val lock = Any()
    inline fun <T> withLock(block: () -> T): T = synchronized(lock) { block() }
}

// Round 4 Area C (P3): bounded id sets must evict the OLDEST
// entry. SharedPreferences StringSets are unordered, so the old
// "convert to list, removeAt(0), save back as a set" evicted an
// arbitrary entry — a fresh tombstone / pending delete could be
// dropped while a years-old one stayed. These lists are stored as
// a JSON array string in insertion order; a legacy StringSet value
// is read once and rewritten in the ordered form on the next save.
internal object OrderedIdListStore {
    // Round 36 Area C (C6): caps apply on READ too, not
    // only on write. A corrupt/oversized stored list
    // (hand-edited, cross-version, or written before a
    // cap existed) returned whole — thousands of
    // tombstones/pending deletes re-serialized on every
    // read-modify-write. Callers pass their store cap
    // (tombstones 200, pending deletes 100, retry order
    // 100); the default is a hard safety bound so no
    // caller reads unbounded. Newest entries win
    // (oldest-first eviction, like addBounded), a
    // duplicate keeps its NEWEST position, and an
    // entry past the id length bound drops.
    internal const val DEFAULT_MAX_IDS = 1_000
    // Round 37 Area C (F4): ONE id bound everywhere an
    // announcement id is judged. A Firestore doc id is
    // at most 1500 BYTES, so no real announcement id
    // exceeds 1500 chars; the parser/retract/store
    // entries reject longer ids whole (never show what
    // cannot be tombstoned). The ENTRY bound below is
    // larger: a stored entry is the ESCAPED id (\\ and
    // \: / \_ double) plus ":version" — a 1500-char id
    // of pure separators escapes to 3000 chars, and the
    // retry key adds its prefix + version. The old 512
    // entry cap silently dropped the tombstone /
    // pending-delete / dispatched / retry entry of any
    // id past ~512 chars, so it showed and stored but
    // could never be retracted — it resurrected.
    internal const val MAX_ANNOUNCEMENT_ID_CHARS = 1_500
    internal const val MAX_ID_CHARS = 4_096

    // Round 38 Area C (NEW-2): is this id one a
    // Firestore document can actually carry? The
    // launch-intent extraction bounded nothing, so a
    // spoofed tap with a mega / slash / "." id reached
    // document(cleanId), which throws — read as
    // Unavailable, which sent the tap path into a
    // billed full-collection fetch per tap, with the
    // mega id logged whole. Definitively-invalid forms
    // (blank, past 1500 chars or 1500 UTF-8 bytes,
    // containing '/', "." / "..", the reserved
    // __.*__ shape) name no doc that can exist: they
    // are refused at extraction and read as Missing
    // at fetch, never Unavailable.
    internal fun isValidAnnouncementId(id: String): Boolean {
        val clean = id.trim()
        return clean.isNotEmpty() &&
            clean.length <= MAX_ANNOUNCEMENT_ID_CHARS &&
            clean.toByteArray(Charsets.UTF_8).size <=
                MAX_ANNOUNCEMENT_ID_CHARS &&
            '/' !in clean &&
            clean != "." && clean != ".." &&
            !(clean.length >= 4 &&
                clean.startsWith("__") &&
                clean.endsWith("__"))
    }

    // Round 39 Area C (F3): the entry-point form.
    // isValidAnnouncementId judges the TRIMMED id
    // (tap/fetch callers pass a cleaned id), but the
    // store entries keep the id VERBATIM — a padded
    // " abc " stored under its spaces never meets the
    // trimmed tap/fetch identity. Every entry that
    // stores, queues, tombstones or posts an id
    // (parser, FCM retract, addPendingDelete,
    // saveAnnouncement, history tombstone/record,
    // dispatched guard, frequency, retry alarm,
    // pending-delete owners) rejects an invalid-form
    // id whole: "a/b", ".", "__x__" used to pass the
    // length-only checks, store/post with a dead tap,
    // and replay document("a/b") threw forever.
    internal fun isStorableAnnouncementId(id: String): Boolean =
        id == id.trim() && isValidAnnouncementId(id)

    // Round 44 Area C (F1): cheap validity gate for
    // candidate scans. The priority scans picked
    // their 500 candidates on cheap fields and only
    // then full-parsed, so 500 pending entries with
    // an invalid id (past 1500, "a/b", "__x__") or a
    // blank title+body filled every slot, the valid
    // pending entry at 501 never parsed, and the
    // next read-modify-write persisted its loss.
    // An entry the full parse would certainly
    // refuse (unstorable canonical id, no title and
    // no body) never takes a candidate slot; the
    // scans then parse until 500 VALID entries
    // within their examined bound. Returns the
    // canonical id (the dedupe key), or null.
    internal fun cheapCandidateAnnouncementId(
        obj: JSONObject
    ): String? {
        val rawId = (obj.opt("id") as? String)
            ?.trim() ?: return null
        val id = MilestoneAnnouncementManager
            .canonicalMilestoneId(rawId) ?: rawId
        if (!isStorableAnnouncementId(id)) return null
        val title = obj.opt("title") as? String
        val body = obj.opt("body") as? String
        if (title.isNullOrBlank() &&
            body.isNullOrBlank()
        ) return null
        return id
    }

    // Round 44 Area C (F1): candidate stamps are
    // bounded before they rank — a raw Long.MAX /
    // far-future start or updated stamp sorted a
    // corrupt entry ahead of every real one and
    // crowded the candidate window. The parser
    // clamps these fields to the same bound.
    internal fun boundedCandidateStamp(raw: Long): Long =
        raw.coerceIn(
            0L, AnnouncementParser.MAX_TIMESTAMP_MILLIS
        )

    // Round 45 Area C: candidate stamps parse like
    // the full parser — an ISO-string updatedAt /
    // startAt (or its *Millis twin carrying an ISO
    // value) ranked 0 under optLong, so a newer ISO
    // copy lost to an older millis copy in the
    // candidate scan and the stale copy persisted.
    // Round 46 Area C: PRECEDENCE, not max, and the
    // full shared alias lists — max across aliases
    // ranked a copy by a future later alias
    // (updatedAtMillis) though the parser's
    // first parseable alias (an old updatedAt)
    // decides the parsed stamp, so the stale
    // copy won the scan and persisted; here the
    // first parseable alias in parser order
    // decides, exactly parseTimestampAlias, and
    // start_at / startsAt / beginAt / updated_at /
    // modifiedAt copies ranked 0 in the scan while
    // the parser read them. One alias table +
    // one precedence: candidate == parser.
    internal fun candidateStampMillis(
        obj: JSONObject,
        vararg keys: String
    ): Long = boundedCandidateStamp(
        AnnouncementParser.parseTimestampAlias(
            keys.map { key ->
                if (obj.has(key)) obj.opt(key) else null
            },
            defaultMillis = 0L
        )
    )

    internal fun candidateEffectiveStartMillis(
        obj: JSONObject
    ): Long {
        val scheduled = candidateStampMillis(
            obj,
            *AnnouncementParser
                .SCHEDULED_TIMESTAMP_ALIASES
                .toTypedArray()
        )
        val start = candidateStampMillis(
            obj,
            *AnnouncementParser
                .START_TIMESTAMP_ALIASES
                .toTypedArray()
        )
        // Parser rule: start falls back to
        // scheduled, effective is the later.
        return maxOf(
            if (start > 0L) start else scheduled,
            scheduled
        )
    }

    internal fun candidateUpdatedMillis(
        obj: JSONObject
    ): Long = candidateStampMillis(
        obj,
        *AnnouncementParser
            .UPDATED_TIMESTAMP_ALIASES
            .toTypedArray()
    )

    // Round 47 Area C: leading zeros are not
    // significant digits. A stamp written
    // 000...0<millis> (32+ zeros, numeric or
    // string) read 0 here while optLong in
    // the real parse read the millis, so a
    // fresh slot/record ranked stale whole.
    // The judge streams decoded chars, skips
    // leading zeros in the integer and
    // exponent parts, and bounds only the
    // SIGNIFICANT digits (32 integer / 32
    // fraction / 10 exponent) — a mega zero
    // run inside the scan limit never copies
    // and never rejects on length alone.
    // Round 50 Area C (F6): ONE stamp-text scan
    // bound for the parser and every cheap
    // judge — past 8,192 chars (a long zero run
    // before the millis) the parser took its
    // default while the cheap slot judge
    // streamed the span and read the millis, so
    // the two disagreed on the same stamp. The
    // judge streams without copying and bounds
    // significant digits, so the shared bound
    // is the slot raw cap; past it both sides
    // reject/default together.
    internal const val MAX_STAMP_TEXT_CHARS =
        4_000_000

    internal fun parseBoundedStampChars(
        // Round 51 Area C (F4): [allowBareLiteral] is
        // the UNQUOTED-literal form only —
        // org.json stringToValue reads a bare
        // 0x<hex> literal as a Long, while a
        // quoted "0x<hex>" stays a String and
        // optLong fails on it. The cheap
        // scanners pass true for a bare
        // literal span, never for a string
        // stamp, so cheap and parser agree.
        // Round 52 Area C (F4): the bare-literal
        // judge is org.json TRUE semantics — a
        // bare 0<digits> literal is OCTAL
        // (recordedAtMillis:031556666524000 is
        // 1767225600000, old, not the decimal
        // future the cheap scan ranked fresh),
        // and hex is UNSIGNED only: -0x10 is a
        // String id/stamp there, never -16.
        allowBareLiteral: Boolean = false,
        next: () -> Char?
    ): Long? {
        var state = 0
        var negative = false
        var plusSign = false
        var firstIntAsciiZero = false
        var hexMode = false
        var hexDigits = 0
        val hexSignificant = StringBuilder()
        var hexOverflow = false
        var intDigits = 0
        val intSignificant = StringBuilder()
        // Round 53 Area C (F7): significant
        // integer digits past the 32 cap are
        // counted, not rejected — a 33-digit
        // stamp is a Double in org.json and
        // optLong saturates it to Long.MAX
        // (bounded to now, fresh), while this
        // judge read null/0, a cliff at 32
        // digits. The dropped count rides
        // the exponent below, bounded.
        var intDroppedDigits = 0
        var fracDigits = 0
        val frac = StringBuilder()
        // Round 48 Area C: fraction leading
        // zeros are not significant either --
        // 0.<40 zeros>1767225600000e53 judged 0
        // (the 32-char fraction cap filled with
        // zeros) while optLong read the millis.
        // Skipped like integer/exponent leading
        // zeros, counted for the exponent shift
        // below; only when the integer part is
        // zero/absent, so 1.000...176 keeps its
        // exact fraction. Significant fraction
        // digits stay bounded at 32.
        var fracLeadingZeros = 0
        var expNegative = false
        var expDigits = 0
        val expSignificant = StringBuilder()
        var expOverflow = false
        // Round 52 Area C (F4): octal tracking
        // for the bare-literal judge — every
        // integer digit must be 0-7 and the
        // significant octal digits stay bounded
        // (21 digits max in a Long).
        var octalValid = true
        val octalSignificant = StringBuilder()
        var octalOverflow = false
        fun intDigit(c: Char) {
            intDigits++
            if (c !in '0'..'7') octalValid = false
            if (octalSignificant.isNotEmpty() ||
                c != '0'
            ) {
                if (octalSignificant.length < 22) {
                    octalSignificant.append(c)
                } else {
                    octalOverflow = true
                }
            }
            if (intSignificant.isEmpty() &&
                c == '0'
            ) {
                return
            }
            if (intSignificant.length < 32) {
                intSignificant.append(c)
            } else {
                intDroppedDigits++
            }
        }
        fun expDigit(c: Char) {
            expDigits++
            if (expSignificant.isEmpty() &&
                c == '0'
            ) {
                return
            }
            if (expSignificant.length < 10) {
                expSignificant.append(c)
            } else {
                expOverflow = true
            }
        }
        while (true) {
            val rawChar = next() ?: break
            // Round 50 Area C (F6): Urdu /
            // Arabic-Indic (and fullwidth)
            // digits fold to ASCII in the ONE
            // stamp judge — {"seconds":
            // "۱۷۶۷۲۲۵۶۰۰"} and a bare Urdu-digit
            // stamp took the default (a future
            // endsAt reloaded expired) while
            // their numeric twins parsed. Every
            // stamp path (parser, cheap slot,
            // field scan) reads this judge.
            // Round 51 Area C (F6): EVERY Nd
            // digit folds (Devanagari
            // {"seconds":"१७६७२२५६००"},
            // Gurmukhi, Bengali — the Urdu twin
            // parsed, these took the default),
            // plus the fullwidth operators
            // ＋/．/ｅ/Ｅ ("＋１７６７．５",
            // fullwidth exponent) and the
            // Arabic decimal ٫ (U+066B). The
            // thousands separator ٬ (U+066C)
            // does NOT fold — its ASCII twin
            // ',' is no grouping mark in this
            // judge either, so both stay null.
            // Supplementary-plane Nd digits
            // arrive as a BMP Nd carrier char
            // from the Text/Span suppliers.
            val c = when {
                Character.getType(rawChar) ==
                    Character.DECIMAL_DIGIT_NUMBER
                        .toInt() ->
                    '0' + Character.digit(rawChar, 10)
                // Round 52 Area C (F6): No/Nl
                // numerals with a single-digit
                // value fold in the stamp judge
                // (²/① name that digit); a
                // multi-digit value (Ⅻ = 12) or
                // fraction (½, numeric -2) does
                // not fold — it would shift the
                // stamp's magnitude.
                (Character.getType(rawChar) ==
                    Character.OTHER_NUMBER.toInt() ||
                    Character.getType(rawChar) ==
                    Character.LETTER_NUMBER.toInt()) &&
                    Character.getNumericValue(
                        rawChar
                    ) in 0..9 ->
                    '0' + Character.getNumericValue(
                        rawChar
                    )
                rawChar == '\uFF0B' -> '+'
                // Round 52 Area C (F6): fullwidth
                // minus / U+2212 sign parity with
                // the fullwidth plus.
                rawChar == '\uFF0D' ||
                    rawChar == '\u2212' -> '-'
                rawChar == '\uFF0E' ||
                    rawChar == '\u066B' -> '.'
                rawChar == '\uFF45' -> 'e'
                rawChar == '\uFF25' -> 'E'
                else -> rawChar
            }
            when (state) {
                0 -> when {
                    c.isWhitespace() -> Unit
                    // Round 53 Area C (F4): a
                    // leading '+' is no stamp on
                    // ANY path. A bare +<now>
                    // literal is a String in
                    // org.json (stringToValue
                    // never starts a number at
                    // '+'), yet the cheap scan
                    // ranked it fresh while the
                    // real parse read it through
                    // optLong's String coercion —
                    // cheap and parser disagreed
                    // on the same slot. The ONE
                    // judge rejects the plus
                    // (quoted "+<now>" and the
                    // fullwidth twin alike; an
                    // exponent plus, 1e+5, is a
                    // real number and stays), and
                    // every parser path routes
                    // through this judge, so a
                    // plus stamp is 0/default
                    // everywhere, never fresh.
                    c == '+' -> return null
                    c == '-' -> {
                        negative = true
                        state = 1
                    }
                    c in '0'..'9' -> {
                        if (intDigits == 0) {
                            firstIntAsciiZero =
                                rawChar == '0'
                        }
                        intDigit(c)
                        state = 2
                    }
                    c == '.' -> state = 3
                    else -> return null
                }
                1 -> when {
                    c in '0'..'9' -> {
                        if (intDigits == 0) {
                            firstIntAsciiZero =
                                rawChar == '0'
                        }
                        intDigit(c)
                        state = 2
                    }
                    c == '.' -> state = 3
                    else -> return null
                }
                2 -> when {
                    c in '0'..'9' -> intDigit(c)
                    // Round 51 Area C (F4): bare
                    // 0x<hex> literal (org.json
                    // Long) — ASCII 0 only, no '+'
                    // sign, bounded significant hex
                    // digits. Round 52 Area C (F4):
                    // hex is UNSIGNED only there —
                    // -0x10 is a String, so a signed
                    // hex form judges null (stamp 0,
                    // id present), never -16.
                    (c == 'x' || c == 'X') &&
                        allowBareLiteral && !plusSign &&
                        !negative &&
                        intDigits == 1 &&
                        firstIntAsciiZero &&
                        intSignificant.isEmpty() -> {
                        hexMode = true
                        state = 8
                    }
                    c == '.' -> state = 3
                    c == 'e' || c == 'E' -> state = 4
                    c.isWhitespace() -> state = 7
                    else -> return null
                }
                8 -> when {
                    // ASCII hex only — a folded
                    // Nd/fullwidth-ｅ digit is no
                    // org.json hex literal.
                    rawChar in '0'..'9' ||
                        rawChar in 'a'..'f' ||
                        rawChar in 'A'..'F' -> {
                        hexDigits++
                        if (hexSignificant.isEmpty() &&
                            c == '0'
                        ) {
                            Unit
                        } else if (
                            hexSignificant.length < 16
                        ) {
                            hexSignificant.append(c)
                        } else {
                            hexOverflow = true
                        }
                    }
                    c.isWhitespace() &&
                        hexDigits > 0 -> state = 7
                    else -> return null
                }
                3 -> when {
                    c in '0'..'9' -> {
                        fracDigits++
                        if (frac.isEmpty() &&
                            intSignificant.isEmpty() &&
                            c == '0'
                        ) {
                            fracLeadingZeros++
                        } else if (frac.length < 32) {
                            frac.append(c)
                        }
                    }
                    (c == 'e' || c == 'E') &&
                        intDigits + fracDigits > 0 ->
                        state = 4
                    c.isWhitespace() &&
                        intDigits + fracDigits > 0 ->
                        state = 7
                    else -> return null
                }
                4 -> when {
                    c == '+' -> state = 5
                    c == '-' -> {
                        expNegative = true
                        state = 5
                    }
                    c in '0'..'9' -> {
                        expDigit(c)
                        state = 6
                    }
                    else -> return null
                }
                5 -> when {
                    c in '0'..'9' -> {
                        expDigit(c)
                        state = 6
                    }
                    else -> return null
                }
                6 -> when {
                    c in '0'..'9' -> expDigit(c)
                    c.isWhitespace() -> state = 7
                    else -> return null
                }
                else -> if (!c.isWhitespace()) {
                    return null
                }
            }
        }
        if (hexMode) {
            // Round 51 Area C (F4): hex magnitude
            // bounded at Long — past it org.json
            // stringToValue leaves a String and
            // optLong reads 0, so null here.
            if (state !in setOf(7, 8) ||
                hexDigits == 0 || hexOverflow
            ) {
                return null
            }
            val significant = hexSignificant
                .toString().uppercase()
            val limit = if (negative) {
                "8000000000000000"
            } else {
                "7FFFFFFFFFFFFFFF"
            }
            if (significant.length == 16 &&
                significant > limit
            ) {
                return null
            }
            if (negative &&
                significant == "8000000000000000"
            ) {
                return Long.MIN_VALUE
            }
            val magnitude = significant
                .ifEmpty { "0" }.toLong(16)
            return if (negative) {
                -magnitude
            } else {
                magnitude
            }
        }
        // Round 52 Area C (F4): bare octal
        // literal — 0<digits 0-7>, no plus sign,
        // no fraction/exponent, ASCII leading
        // zero. An 8/9 digit (08, 019) is no
        // octal and falls through to the decimal
        // judge, like org.json's Double fallback.
        // Past Long magnitude it judges null,
        // like the bounded hex form.
        if (allowBareLiteral && !plusSign &&
            firstIntAsciiZero && intDigits >= 2 &&
            octalValid && fracDigits == 0 &&
            expDigits == 0 && state in setOf(2, 7)
        ) {
            // Round 53 Area C (F7): an octal
            // literal past Long magnitude falls
            // back to a Double in org.json and
            // optLong saturates — MAX/MIN here,
            // never the 0 cliff.
            if (octalOverflow) {
                return if (negative) {
                    Long.MIN_VALUE
                } else {
                    Long.MAX_VALUE
                }
            }
            val significant =
                octalSignificant.toString()
            if (significant.length > 21) {
                return if (negative &&
                    significant ==
                    "1" + "0".repeat(21)
                ) {
                    Long.MIN_VALUE
                } else {
                    null
                }
            }
            val magnitude = significant
                .ifEmpty { "0" }.toLong(8)
            return if (negative) {
                -magnitude
            } else {
                magnitude
            }
        }
        // Round 53 Area C (F7): an exponent
        // past the significant cap saturates
        // like the Double optLong reads —
        // 1e400 is Long.MAX (bounded to now),
        // 1e-400 is 0, never null/0-fresh
        // disagreement. A zero mantissa
        // stays 0 either way.
        if (expOverflow &&
            intDigits + fracDigits > 0
        ) {
            val mantissaZero =
                intSignificant.isEmpty() &&
                    frac.isEmpty()
            return when {
                mantissaZero -> 0L
                expNegative -> 0L
                negative -> Long.MIN_VALUE
                else -> Long.MAX_VALUE
            }
        }
        if (state !in setOf(2, 3, 6, 7) ||
            intDigits + fracDigits == 0
        ) {
            return null
        }
        val normalized = buildString {
            if (negative) append('-')
            append(
                intSignificant.ifEmpty { "0" }
            )
            val fracTrimmed =
                frac.toString().trimEnd('0')
            if (fracTrimmed.isNotEmpty()) {
                append('.')
                append(fracTrimmed)
            }
            if (expDigits > 0 ||
                intDroppedDigits > 0 ||
                (fracLeadingZeros > 0 &&
                    fracTrimmed.isNotEmpty())
            ) {
                // Each skipped fraction leading
                // zero scaled the value by 10;
                // the exponent shifts back. Each
                // dropped integer digit scaled
                // it down by 10; the exponent
                // shifts forward (F7).
                val expValue =
                    (expSignificant.toString()
                        .toLongOrNull() ?: 0L) *
                        (if (expNegative) -1L else 1L)
                val effectiveExp = expValue +
                    intDroppedDigits.toLong() -
                    if (fracTrimmed.isNotEmpty()) {
                        fracLeadingZeros.toLong()
                    } else {
                        0L
                    }
                append('e')
                append(effectiveExp)
            }
        }
        return normalized.toLongOrNull()
            ?: normalized.toDoubleOrNull()
                // Round 53 Area C (F7): 1e400
                // is +Infinity as a Double and
                // optLong saturates it to
                // Long.MAX — the isFinite guard
                // read null/0 here, so cheap
                // ranked stale what the parser
                // bounded to now. Saturate
                // like the cast below; NaN
                // cannot arise from this
                // normalized form.
                ?.takeIf { !it.isNaN() }
                ?.let { value ->
                    when {
                        value >=
                            Long.MAX_VALUE.toDouble() ->
                            Long.MAX_VALUE
                        value <=
                            Long.MIN_VALUE.toDouble() ->
                            Long.MIN_VALUE
                        else -> value.toLong()
                    }
                }
    }
    // Round 52 Area C (F6): ONE supplementary
    // stamp-digit carrier — Nd digits and
    // single-digit No/Nl numerals hand the
    // judge a BMP Nd carrier with the same
    // value, however written (literal pair or
    // escaped pair, text or span).
    private fun stampDigitCarrier(
        codePoint: Int
    ): Char? {
        if (codePoint <= 0xFFFF) return null
        val type = Character.getType(codePoint)
        val value = when {
            type == Character.DECIMAL_DIGIT_NUMBER
                .toInt() ->
                Character.digit(codePoint, 10)
            (type == Character.OTHER_NUMBER.toInt() ||
                type ==
                Character.LETTER_NUMBER.toInt()) &&
                Character.getNumericValue(
                    codePoint
                ) in 0..9 ->
                Character.getNumericValue(codePoint)
            else -> return null
        }
        return '\u0966' + value
    }

    internal fun parseBoundedStampText(
        text: String,
        allowBareLiteral: Boolean = false
    ): Long? {
        // Round 50 Area C (F6): the shared bound
        // judges here too, so no caller can
        // drift from the cheap judges.
        if (text.length > MAX_STAMP_TEXT_CHARS) {
            return null
        }
        var index = 0
        return parseBoundedStampChars(allowBareLiteral) {
            if (index >= text.length) {
                null
            } else {
                // Round 51 Area C (F6): a
                // supplementary-plane Nd digit
                // is a surrogate pair — hand the
                // judge a BMP Nd carrier char
                // (Devanagari digit) with the
                // same value; its fold reads it
                // and the ASCII-0 hex guard
                // stays honest.
                val codePoint =
                    Character.codePointAt(text, index)
                val carrier =
                    stampDigitCarrier(codePoint)
                if (carrier != null) {
                    index += 2
                    carrier
                } else {
                    text[index++]
                }
            }
        }
    }
    // Stamp value in raw[start, end) without
    // copying it — a string stamp past the
    // 64-char token cap (65+ leading zeros)
    // judges in place, JSON escapes decoded
    // on the fly like the real parse.
    internal fun parseBoundedStampSpan(
        raw: String,
        start: Int,
        end: Int,
        decodeEscapes: Boolean,
        allowBareLiteral: Boolean = false
    ): Long? {
        if (end - start > MAX_STAMP_TEXT_CHARS) {
            return null
        }
        var index = start
        return parseBoundedStampChars(allowBareLiteral) {
            if (index >= end) {
                null
            } else if (decodeEscapes &&
                raw[index] == '\\' &&
                index + 1 < end
            ) {
                val e = raw[index + 1]
                when (e) {
                    'u' -> {
                        val code =
                            if (index + 5 < end) {
                                raw.substring(
                                    index + 2,
                                    index + 6
                                ).toIntOrNull(16)
                            } else {
                                null
                            }
                        // Round 51 Area C (F6): an
                        // escaped surrogate pair
                        // naming an Nd digit decodes
                        // to the same carrier the
                        // literal pair yields, so a
                        // string stamp judges alike
                        // however it was written.
                        val low =
                            if (code != null &&
                                code in 0xD800..0xDBFF &&
                                index + 11 < end &&
                                raw[index + 6] == '\\' &&
                                raw[index + 7] == 'u'
                            ) {
                                raw.substring(
                                    index + 8,
                                    index + 12
                                ).toIntOrNull(16)
                            } else {
                                null
                            }
                        val pair = if (code != null &&
                            low != null &&
                            low in 0xDC00..0xDFFF
                        ) {
                            Character.toCodePoint(
                                code.toChar(),
                                low.toChar()
                            )
                        } else {
                            -1
                        }
                        val carrier =
                            stampDigitCarrier(pair)
                        if (carrier != null) {
                            index += 12
                            carrier
                        } else {
                            index += 6
                            code?.toChar() ?: '\u0000'
                        }
                    }
                    'n' -> {
                        index += 2
                        '\n'
                    }
                    't' -> {
                        index += 2
                        '\t'
                    }
                    'r' -> {
                        index += 2
                        '\r'
                    }
                    'b' -> {
                        index += 2
                        '\b'
                    }
                    'f' -> {
                        index += 2
                        '\u000C'
                    }
                    else -> {
                        index += 2
                        e
                    }
                }
            } else {
                // Round 51 Area C (F6): literal
                // supplementary-plane Nd digit,
                // same BMP carrier as the text
                // supplier.
                val codePoint =
                    Character.codePointAt(raw, index)
                val carrier =
                    if (index + 1 < end) {
                        stampDigitCarrier(codePoint)
                    } else {
                        null
                    }
                if (carrier != null) {
                    index += 2
                    carrier
                } else {
                    raw[index++]
                }
            }
        }
    }

    // Round 53 Area C (F4): a parsed JSON
    // stamp value judged by the ONE stamp
    // judge, never raw optLong — a bare or
    // quoted +<now> String coerced fresh
    // through optLong while every cheap
    // scan reads it 0. A Number keeps its
    // org.json reading (octal/hex already
    // Longs; a 1e400 / 33-digit Double
    // saturates to Long.MAX like the cast
    // optLong makes; NaN is 0); a String
    // judges by parseBoundedStampText;
    // anything else is 0.
    internal fun stampValueOrZero(raw: Any?): Long =
        when (raw) {
            is Number -> {
                val d = raw.toDouble()
                when {
                    d.isNaN() -> 0L
                    d >= Long.MAX_VALUE.toDouble() ->
                        Long.MAX_VALUE
                    d <= Long.MIN_VALUE.toDouble() ->
                        Long.MIN_VALUE
                    else -> raw.toLong()
                }
            }
            is String ->
                parseBoundedStampText(raw) ?: 0L
            else -> 0L
        }

    // Round 45 Area C: structural bounded stamp scan
    // of a JSON raw — field-name tokens at exactly
    // [fieldDepth] only, string contents consumed
    // whole (a title carrying
    // "\"recordedAtMillis\":<now>" or a nested
    // announcement object carrying the field never
    // ranks), ASCII digits only (non-ASCII digits
    // overflowed the old (ch - '0') scan), string
    // numeric stamps coerced like optLong, scan
    // capped at [maxScanChars] so a mega raw is
    // never parsed whole to learn its recency.
    // Round 46 Area C: LAST occurrence per parent
    // object wins, like org.json — max across
    // duplicates ranked a slot/record by a fake
    // future first stamp the real parse discards
    // for the stale last one. A non-scalar value
    // (array/object/bool/null) for a scalar stamp
    // field is 0, like optLong — an array
    // [future] ranked fresh whole. Only a field
    // named in [arrayStampFields] (the frequency
    // timestamps list, a real array in the parse)
    // contributes its last array's max direct
    // numeric element. The result is the max over
    // parent objects of each parent's last value
    // (a history slot's newest entry), never a
    // max over duplicates inside one object. A
    // scan truncated at [maxScanChars] may miss
    // the true last occurrence — callers rank
    // that unknown, never stale/fresh (allKnown
    // fair allowance, frequency mega tier).
    internal fun boundedJsonFieldStampMax(
        raw: String,
        fields: Set<String>,
        fieldDepth: Int,
        maxScanChars: Int,
        arrayStampFields: Set<String> = emptySet()
    ): Map<String, Long> {
        val limit = minOf(
            raw.length, maxScanChars.coerceAtLeast(0)
        )
        val lastByParent =
            mutableMapOf<String, MutableMap<Int, Long>>()
        // Bracket stack: parent-object id for a '{'
        // opening at fieldDepth-1, -1 otherwise.
        val bracketStack = mutableListOf<Int>()
        var parentSeq = 0
        fun currentParent(): Int =
            bracketStack.lastOrNull { it > 0 } ?: 0
        fun parseAsciiStamp(text: String): Long? =
            parseBoundedStampText(text)
        fun parseStampSpan(
            start: Int,
            end: Int,
            decodeEscapes: Boolean,
            allowBareLiteral: Boolean = false
        ): Long? =
            // Round 50 Area C (F6): past the
            // shared stamp bound the cheap
            // judge rejects like the parser.
            if (end - start > MAX_STAMP_TEXT_CHARS) {
                null
            } else {
                parseBoundedStampSpan(
                    raw, start, end, decodeEscapes,
                    allowBareLiteral
                )
            }
        // Round 53 Area C (F6): a bare numeric
        // token is the WHOLE org.json literal
        // (readLiteral ends only at
        // {}[]/\\:,=;# space tab FF LF CR) —
        // <now>abc / 0x10g / 010a / 1e5x are
        // Strings there and optLong reads 0,
        // while the old decimal-charset end
        // stopped at the letters and judged
        // the digit prefix fresh. The shared
        // stamp judge rejects the trailing
        // letters whole.
        // Round 54 Area C (F5): org.json
        // whitespace is EVERY char <= ' '
        // (VT/BS/BEL/NUL controls
        // included), and a bare literal
        // ends at the same class — the
        // enumerated space/tab/FF/LF/CR set
        // ranked a genuine slot malformed
        // while JSONArray parsed it whole.
        fun isLiteralDelimiter(c: Char): Boolean =
            c <= ' ' || c in "{}[]/\\:,=;#"
        fun numericTokenEnd(start: Int): Int {
            var e = start
            while (e < limit &&
                !isLiteralDelimiter(raw[e])
            ) e++
            return e
        }
        // String token at [start] (a quote): decoded
        // content (null past 64 chars) to end index.
        // Round 46 Area C: cheaper — scan to the
        // closing quote first (no StringBuilder for
        // the mega title/body strings a slot scan
        // walks past); only a short escaped token
        // pays the decode loop. The scan never
        // passes [limit].
        fun stringToken(
            start: Int
        ): Triple<String?, Int, Boolean> {
            // Round 52 Area C (F4): single-quoted
            // keys/values scan like double-quoted
            // ones (org.json reads both).
            val quote = raw[start]
            var i = start + 1
            var hasEscape = false
            while (i < limit) {
                val c = raw[i]
                if (c == '\\') {
                    hasEscape = true
                    i += 2
                    continue
                }
                if (c == quote) break
                i++
            }
            if (i >= limit) {
                return Triple(null, limit, false)
            }
            val end = i + 1
            if (!hasEscape) {
                return Triple(
                    if (i - start - 1 <= 64) {
                        raw.substring(start + 1, i)
                    } else {
                        null
                    },
                    end,
                    true
                )
            }
            val sb = StringBuilder()
            var tooLong = false
            var j = start + 1
            while (j < i) {
                val c = raw[j]
                if (c == '\\' && j + 1 < i) {
                    val e = raw[j + 1]
                    if (sb.length < 64) {
                        when (e) {
                            'u' -> {
                                val code =
                                    if (j + 5 < i) {
                                        raw.substring(
                                            j + 2, j + 6
                                        ).toIntOrNull(16)
                                    } else {
                                        null
                                    }
                                if (code != null) {
                                    sb.append(code.toChar())
                                } else {
                                    tooLong = true
                                }
                            }
                            'n' -> sb.append('\n')
                            't' -> sb.append('\t')
                            'r' -> sb.append('\r')
                            else -> sb.append(e)
                        }
                    } else {
                        tooLong = true
                    }
                    j += if (e == 'u') 6 else 2
                } else {
                    if (sb.length < 64) {
                        sb.append(c)
                    } else {
                        tooLong = true
                    }
                    j++
                }
            }
            return Triple(
                if (tooLong) null else sb.toString(),
                end,
                true
            )
        }
        fun record(field: String, stamp: Long?) {
            // Last occurrence in this parent wins;
            // a non-scalar / unparseable scalar is
            // 0, exactly the optLong fallback.
            lastByParent.getOrPut(field) {
                mutableMapOf()
            }[currentParent()] = stamp ?: 0L
        }
        // Round 52 Area C (F4): org.json
        // whitespace/comments between tokens —
        // tab/space/LF/CR and //, /* */, #
        // comments only (NBSP/U+2028 between
        // tokens is malformed there, never
        // skipped here either).
        fun skipWsFrom(from: Int): Int {
            var j = from
            while (j < limit) {
                val c = raw[j]
                when {
                    // Round 53 Area C (F5): FF is
                    // whitespace in org.json
                    // nextClean, and a // or #
                    // comment ends at CR as well
                    // as LF — a FF between tokens
                    // or a CR-terminated comment
                    // ranked a genuine slot
                    // malformed/stale here while
                    // JSONArray parsed it whole.
                    // Round 54 Area C (F5):
                    // c <= ' ' is org.json
                    // whitespace (see above).
                    c <= ' ' -> j++
                    c == '#' ||
                        (c == '/' && j + 1 < limit &&
                            raw[j + 1] == '/') -> {
                        while (j < limit &&
                            raw[j] != '\n' &&
                            raw[j] != '\r'
                        ) j++
                    }
                    c == '/' && j + 1 < limit &&
                        raw[j + 1] == '*' -> {
                        var k = j + 2
                        var closed = false
                        while (k + 1 < limit) {
                            if (raw[k] == '*' &&
                                raw[k + 1] == '/'
                            ) {
                                closed = true
                                break
                            }
                            k++
                        }
                        j = if (closed) k + 2 else limit
                    }
                    else -> return j
                }
            }
            return j
        }
        // Round 52 Area C (F4): an unquoted key
        // token (org.json readLiteral ends only
        // at {}[]/\\:,=;# space tab FF LF CR),
        // bounded collection like stringToken.
        fun literalToken(
            start: Int
        ): Pair<String?, Int> {
            var j = start
            while (j < limit &&
                !isLiteralDelimiter(raw[j])
            ) j++
            val token = if (j - start in 1..64) {
                raw.substring(start, j)
            } else {
                null
            }
            return token to j
        }
        var depth = 0
        var i = 0
        // Round 52 Area C (F4): BOM leading only.
        if (i < limit && raw[i] == '\uFEFF') i++
        while (i < limit) {
            val c = raw[i]
            when {
                // Comments never carry a field.
                c == '#' ||
                    (c == '/' && i + 1 < limit &&
                        (raw[i + 1] == '/' ||
                            raw[i + 1] == '*')) ->
                    i = skipWsFrom(i)
                c == '"' || c == '\'' ||
                    // Round 52 Area C (F4): an
                    // unquoted key at field depth
                    // ({recordedAtMillis:123})
                    // records like the quoted form.
                    (depth == fieldDepth &&
                        !isLiteralDelimiter(c)) -> {
                    val (token, end) =
                        if (c == '"' || c == '\'') {
                            val (t, e, _) =
                                stringToken(i)
                            t to e
                        } else {
                            literalToken(i)
                        }
                    i = end
                    if (token != null && token in fields &&
                        depth == fieldDepth
                    ) {
                        var j = skipWsFrom(i)
                        // Round 51 Area C (F4):
                        // org.json's key separator is
                        // ':' or '=' with an optional
                        // '>' ("field"=>123 parses
                        // there, ranked 0 here).
                        if (j < limit &&
                            (raw[j] == ':' ||
                                raw[j] == '=')
                        ) {
                            val equals = raw[j] == '='
                            j = skipWsFrom(j + 1)
                            if (equals && j < limit &&
                                raw[j] == '>'
                            ) {
                                j = skipWsFrom(j + 1)
                            }
                            if (j < limit) {
                                when {
                                    // Round 52 Area C
                                    // (F4): single-quoted
                                    // stamp values judge
                                    // like double-quoted.
                                    raw[j] == '"' ||
                                        raw[j] == '\'' -> {
                                        val (value, vEnd,
                                            closed) =
                                            stringToken(j)
                                        record(
                                            token,
                                            when {
                                                token in
                                                    arrayStampFields ->
                                                    null
                                                value != null ->
                                                    parseAsciiStamp(
                                                        value
                                                    )
                                                // Past the
                                                // 64-char
                                                // token cap:
                                                // judge the
                                                // span in
                                                // place
                                                // (leading
                                                // zeros).
                                                closed ->
                                                    parseStampSpan(
                                                        j + 1,
                                                        vEnd - 1,
                                                        true
                                                    )
                                                else -> null
                                            }
                                        )
                                        i = vEnd
                                    }
                                    raw[j] == '[' &&
                                        token in
                                        arrayStampFields -> {
                                        // Round 58 Area C
                                        // (F1): the element /
                                        // separator state
                                        // machine judges
                                        // EVERY depth with a
                                        // bracket-type stack,
                                        // like org.json — a
                                        // nested malformed
                                        // element
                                        // ([now,[1:2]],
                                        // [now,["a" "b"]],
                                        // [now,[,]],
                                        // [now,{x}],
                                        // [[now}]) ranked
                                        // fresh whole while
                                        // org.json rejects
                                        // the array. Frame
                                        // states: '[' 0
                                        // element-or-close,
                                        // 1 separator-or-
                                        // close, 2 element-
                                        // or-close after a
                                        // separator (a
                                        // trailing , or ;
                                        // stays legal, a
                                        // leading/double
                                        // one is malformed);
                                        // '{' 0 key-or-
                                        // close, 1 colon,
                                        // 2 value, 3
                                        // separator-or-
                                        // close, 4 key-or-
                                        // close after a
                                        // separator. Only
                                        // direct elements of
                                        // the outer array
                                        // carry a stamp.
                                        var k = j
                                        var arrayBest: Long? =
                                            null
                                        var arrayMalformed =
                                            false
                                        val frames =
                                            mutableListOf<
                                                Pair<Char, Int>
                                            >()
                                        fun setState(
                                            state: Int
                                        ) {
                                            val top =
                                                frames.last()
                                            frames[
                                                frames
                                                    .lastIndex
                                            ] = top.first to
                                                state
                                        }
                                        fun elementDone() {
                                            // A value just
                                            // completed in
                                            // the top frame.
                                            val (kind, _) =
                                                frames.last()
                                            setState(
                                                if (kind ==
                                                    '['
                                                ) {
                                                    1
                                                } else {
                                                    3
                                                }
                                            )
                                        }
                                        fun valueStartOk():
                                            Boolean {
                                            val (kind, st) =
                                                frames.last()
                                            return if (
                                                kind == '['
                                            ) {
                                                st == 0 ||
                                                    st == 2
                                            } else {
                                                st == 2
                                            }
                                        }
                                        while (k < limit) {
                                            val c = raw[k]
                                            when {
                                                c == '#' ||
                                                    (c == '/' &&
                                                        k + 1 <
                                                        limit &&
                                                        (raw[k + 1] ==
                                                            '/' ||
                                                            raw[k + 1] ==
                                                            '*')) ->
                                                    k =
                                                        skipWsFrom(k)
                                                c <= ' ' -> k++
                                                c == '[' ||
                                                    c == '{' -> {
                                                    if (frames
                                                            .isNotEmpty() &&
                                                        !valueStartOk()
                                                    ) {
                                                        arrayMalformed =
                                                            true
                                                    }
                                                    frames.add(
                                                        c to 0
                                                    )
                                                    k++
                                                }
                                                c == ']' ||
                                                    c == '}' -> {
                                                    val (kind,
                                                        st) =
                                                        frames
                                                            .last()
                                                    if ((kind ==
                                                            '[' &&
                                                            c !=
                                                            ']') ||
                                                        (kind ==
                                                            '{' &&
                                                            c !=
                                                            '}') ||
                                                        // {x} /
                                                        // {x:}
                                                        // close
                                                        // where
                                                        // a colon
                                                        // / value
                                                        // belongs.
                                                        (kind ==
                                                            '{' &&
                                                            (st ==
                                                                1 ||
                                                                st ==
                                                                2))
                                                    ) {
                                                        arrayMalformed =
                                                            true
                                                    }
                                                    frames
                                                        .removeAt(
                                                            frames
                                                                .lastIndex
                                                        )
                                                    k++
                                                    if (frames
                                                            .isEmpty()
                                                    ) {
                                                        break
                                                    }
                                                    elementDone()
                                                }
                                                c == ',' ||
                                                    c == ';' -> {
                                                    val (kind,
                                                        st) =
                                                        frames
                                                            .last()
                                                    when {
                                                        kind ==
                                                            '[' &&
                                                            st ==
                                                            1 ->
                                                            setState(
                                                                2
                                                            )
                                                        kind ==
                                                            '{' &&
                                                            st ==
                                                            3 ->
                                                            setState(
                                                                4
                                                            )
                                                        else ->
                                                            arrayMalformed =
                                                                true
                                                    }
                                                    k++
                                                }
                                                c == ':' ||
                                                    c == '=' -> {
                                                    val (kind,
                                                        st) =
                                                        frames
                                                            .last()
                                                    if (kind ==
                                                        '{' &&
                                                        st == 1
                                                    ) {
                                                        var m =
                                                            skipWsFrom(
                                                                k + 1
                                                            )
                                                        if (c ==
                                                            '=' &&
                                                            m <
                                                            limit &&
                                                            raw[m] ==
                                                            '>'
                                                        ) {
                                                            m =
                                                                skipWsFrom(
                                                                    m + 1
                                                                )
                                                        }
                                                        setState(
                                                            2
                                                        )
                                                        k = m
                                                    } else {
                                                        arrayMalformed =
                                                            true
                                                        k++
                                                    }
                                                }
                                                c == '"' ||
                                                    c == '\'' -> {
                                                    val (v, vEnd,
                                                        closed) =
                                                        stringToken(k)
                                                    val (kind,
                                                        st) =
                                                        frames
                                                            .last()
                                                    when {
                                                        kind ==
                                                            '{' &&
                                                            (st ==
                                                                0 ||
                                                                st ==
                                                                4) ->
                                                            setState(
                                                                1
                                                            )
                                                        valueStartOk() -> {
                                                            if (frames
                                                                    .size ==
                                                                1
                                                            ) {
                                                                (v?.let {
                                                                    parseAsciiStamp(
                                                                        it
                                                                    )
                                                                } ?: if (closed) {
                                                                    parseStampSpan(
                                                                        k + 1,
                                                                        vEnd - 1,
                                                                        true
                                                                    )
                                                                } else {
                                                                    null
                                                                })?.let {
                                                                    arrayBest =
                                                                        maxOf(
                                                                            arrayBest
                                                                                ?: Long.MIN_VALUE,
                                                                            it
                                                                        )
                                                                }
                                                            }
                                                            elementDone()
                                                        }
                                                        else ->
                                                            arrayMalformed =
                                                                true
                                                    }
                                                    k = vEnd
                                                }
                                                !isLiteralDelimiter(
                                                    c
                                                ) -> {
                                                    val e =
                                                        numericTokenEnd(k)
                                                    val (kind,
                                                        st) =
                                                        frames
                                                            .last()
                                                    when {
                                                        kind ==
                                                            '{' &&
                                                            (st ==
                                                                0 ||
                                                                st ==
                                                                4) ->
                                                            setState(
                                                                1
                                                            )
                                                        valueStartOk() -> {
                                                            if (frames
                                                                    .size ==
                                                                1
                                                            ) {
                                                                parseStampSpan(
                                                                    k, e,
                                                                    false,
                                                                    allowBareLiteral = true
                                                                )?.let {
                                                                    arrayBest =
                                                                        maxOf(
                                                                            arrayBest
                                                                                ?: Long.MIN_VALUE,
                                                                            it
                                                                        )
                                                                }
                                                            }
                                                            elementDone()
                                                        }
                                                        else ->
                                                            arrayMalformed =
                                                                true
                                                    }
                                                    k = e
                                                }
                                                else -> {
                                                    // A stray
                                                    // delimiter
                                                    // (/ \ >
                                                    // ...) where
                                                    // a token
                                                    // belongs.
                                                    arrayMalformed =
                                                        true
                                                    k++
                                                }
                                            }
                                        }
                                        if (frames
                                                .isNotEmpty() &&
                                            limit >= raw.length
                                        ) {
                                            // Unterminated
                                            // at the real
                                            // end (a line
                                            // comment ate
                                            // the closer):
                                            // malformed,
                                            // never fresh.
                                            // A scan
                                            // truncated by
                                            // maxScanChars
                                            // keeps its
                                            // best, as
                                            // before.
                                            arrayMalformed =
                                                true
                                        }
                                        record(
                                            token,
                                            if (arrayMalformed) {
                                                null
                                            } else {
                                                arrayBest
                                            }
                                        )
                                        i = k
                                    }
                                    // Round 54
                                    // Area C (F4):
                                    // a bare scalar
                                    // judges whole
                                    // whatever it
                                    // starts with —
                                    // an Nd-led
                                    // stamp ranked
                                    // 0 here while
                                    // the parser
                                    // reads it
                                    // fresh.
                                    !isLiteralDelimiter(
                                        raw[j]
                                    ) &&
                                        raw[j] != '[' &&
                                        raw[j] != '{' &&
                                        token !in
                                        arrayStampFields -> {
                                        val e =
                                            numericTokenEnd(j)
                                        record(
                                            token,
                                            parseStampSpan(
                                                j, e, false,
                                                allowBareLiteral = true
                                            )
                                        )
                                        i = e
                                    }
                                    else -> {
                                        // Array/object/
                                        // bool/null for a
                                        // scalar field (or
                                        // a scalar for an
                                        // array field):
                                        // 0, and the main
                                        // loop consumes
                                        // the structure so
                                        // depth/parent
                                        // tracking stays
                                        // exact.
                                        record(token, null)
                                        i = j
                                    }
                                }
                            }
                        }
                    }
                }
                c == '{' || c == '[' -> {
                    bracketStack.add(
                        if (c == '{' &&
                            depth == fieldDepth - 1
                        ) {
                            ++parentSeq
                        } else {
                            -1
                        }
                    )
                    depth++
                    i++
                }
                c == '}' || c == ']' -> {
                    if (bracketStack.isNotEmpty()) {
                        bracketStack.removeAt(
                            bracketStack.lastIndex
                        )
                    }
                    depth--
                    i++
                }
                else -> i++
            }
        }
        // Round 63 Area C (F1): the parent
        // is judged whole for EVERY stamp
        // field, scalar too — the poison
        // pass ran only when an array field
        // was named and zeroed only it, so
        // a scalar stamp in a garbage
        // parent (trailing token, missing
        // comma, malformed duplicate)
        // ranked fresh while org.json
        // rejects the raw whole.
        // Round 59 Area C (F1): the PARENT
        // object is judged whole for an
        // array stamp — {"timestamps":
        // [now]]} (extra closer), a missing
        // comma beside the field
        // ({"x":1 "timestamps":[now]} /
        // {"timestamps":[now] "x":1}), and
        // a duplicate whose FIRST value is
        // malformed ({"timestamps":[1:2],
        // "timestamps":[now]}) all ranked
        // fresh while org.json rejects the
        // parent whole. One structural
        // pass with the same frame states
        // as the array judge poisons the
        // malformed parent (parent ids in
        // the same encounter order as the
        // scan above); a legit duplicate
        // still last-wins, a malformed
        // sibling parent poisons only
        // itself, and a scan truncated by
        // maxScanChars never poisons on
        // the unclosed tail.
        if (fields.isNotEmpty()) {
            val frames =
                mutableListOf<Triple<Char, Int, Int>>()
            val poisoned = mutableSetOf<Int>()
            var seq = 0
            var lastClosedParent = 0
            fun poison() {
                poisoned.add(
                    frames.lastOrNull {
                        it.third > 0
                    }?.third ?: lastClosedParent
                )
            }
            fun setFrameState(state: Int) {
                val top = frames.last()
                frames[frames.lastIndex] =
                    Triple(top.first, state, top.third)
            }
            fun elementDone() {
                setFrameState(
                    if (frames.last().first == '[') {
                        1
                    } else {
                        3
                    }
                )
            }
            fun valueStartOk(): Boolean {
                val (kind, st) = frames.last()
                return if (kind == '[') {
                    st == 0 || st == 2
                } else {
                    st == 2
                }
            }
            fun tokenDone() {
                if (frames.isEmpty()) return
                val (kind, st) = frames.last()
                when {
                    kind == '{' &&
                        (st == 0 || st == 4) ->
                        setFrameState(1)
                    valueStartOk() -> elementDone()
                    else -> poison()
                }
            }
            var v = 0
            if (v < limit && raw[v] == '\uFEFF') v++
            // Round 60 Area C (F1): leading
            // garbage before the root (]{...}
            // / ,{...}) poisons every parent —
            // org.json rejects the raw whole,
            // while the closer/comma alone
            // poisoned only parent 0 and the
            // array stamp ranked fresh.
            var sawRoot = false
            var leadingGarbage = false
            // Round 62 Area C (F1):
            // trailing garbage after the
            // root closes — a second root,
            // a bare literal / string /
            // number — poisons every
            // parent like leading garbage:
            // org.json rejects the raw
            // whole, while the trailing
            // token alone poisoned only
            // parent 0 (or nothing) and
            // the array stamp ranked
            // fresh. Whitespace and
            // comments after the root
            // stay legit, and a scan
            // truncated by maxScanChars
            // never sees the tail.
            var rootClosed = false
            var trailingGarbage = false
            fun noteOutsideRoot() {
                if (frames.isEmpty() && !sawRoot) {
                    leadingGarbage = true
                } else if (frames.isEmpty() &&
                    rootClosed
                ) {
                    trailingGarbage = true
                }
            }
            while (v < limit) {
                val c = raw[v]
                when {
                    c <= ' ' -> v++
                    c == '#' ||
                        (c == '/' && v + 1 < limit &&
                            (raw[v + 1] == '/' ||
                                raw[v + 1] == '*')) ->
                        v = skipWsFrom(v)
                    c == '"' || c == '\'' -> {
                        noteOutsideRoot()
                        val (_, end, closed) =
                            stringToken(v)
                        // Round 60 Area C (F1): an
                        // invalid escape in a
                        // sibling string ("\\q" /
                        // "\\u12G4" beside the
                        // array, or inside it)
                        // poisons the parent —
                        // org.json rejects the
                        // string whole while the
                        // scan decoded it leniently
                        // and ranked fresh.
                        if (closed) {
                            var e = v + 1
                            var badEscape = false
                            while (e < end - 1) {
                                if (raw[e] == '\\' &&
                                    e + 1 < end - 1
                                ) {
                                    val esc = raw[e + 1]
                                    if (esc == 'u') {
                                        val hexOk =
                                            e + 5 < end &&
                                                (e + 2..e + 5)
                                                    .all {
                                                        raw[it] in
                                                            "0123456789abcdefABCDEF"
                                                    }
                                        if (!hexOk) {
                                            badEscape = true
                                        }
                                        e += 6
                                    } else if (esc in
                                        "\"\\/bfnrt'"
                                    ) {
                                        e += 2
                                    } else {
                                        badEscape = true
                                        e += 2
                                    }
                                } else {
                                    e++
                                }
                            }
                            if (badEscape) poison()
                        }
                        if (!closed) {
                            if (limit >= raw.length) {
                                poison()
                            }
                            v = limit
                        } else {
                            tokenDone()
                            v = end
                        }
                    }
                    c == '[' || c == '{' -> {
                        // Round 62 Area C (F1):
                        // a second root after
                        // the first closed.
                        // Cluster B fix: the FIRST
                        // root bracket is not leading
                        // garbage — noteOutsideRoot()
                        // here ran before sawRoot was
                        // set, so every legit raw
                        // poisoned itself and every
                        // mega frequency record
                        // ranked 0/stale. Only a
                        // bracket after the root
                        // closed is trailing garbage.
                        if (frames.isEmpty() &&
                            rootClosed
                        ) {
                            trailingGarbage = true
                        }
                        sawRoot = true
                        if (frames.isNotEmpty() &&
                            !valueStartOk()
                        ) {
                            poison()
                        }
                        val parentId =
                            if (c == '{' &&
                                frames.size ==
                                fieldDepth - 1
                            ) {
                                ++seq
                            } else {
                                0
                            }
                        frames.add(
                            Triple(c, 0, parentId)
                        )
                        v++
                    }
                    c == ']' || c == '}' -> {
                        noteOutsideRoot()
                        if (frames.isEmpty()) {
                            poisoned.add(
                                lastClosedParent
                            )
                        } else {
                            val (kind, st, pid) =
                                frames.last()
                            if ((kind == '[' &&
                                    c != ']') ||
                                (kind == '{' &&
                                    c != '}') ||
                                (kind == '{' &&
                                    (st == 1 ||
                                        st == 2))
                            ) {
                                poison()
                            }
                            frames.removeAt(
                                frames.lastIndex
                            )
                            if (frames.isEmpty()) {
                                rootClosed = true
                            }
                            if (pid > 0) {
                                lastClosedParent = pid
                            }
                            if (frames.isNotEmpty()) {
                                elementDone()
                            }
                        }
                        v++
                    }
                    c == ',' || c == ';' -> {
                        noteOutsideRoot()
                        if (frames.isEmpty()) {
                            poison()
                        } else {
                            val (kind, st) =
                                frames.last()
                            when {
                                kind == '[' &&
                                    st == 1 ->
                                    setFrameState(2)
                                kind == '{' &&
                                    st == 3 ->
                                    setFrameState(4)
                                else -> poison()
                            }
                        }
                        v++
                    }
                    c == ':' || c == '=' -> {
                        // Round 61 Area C (F1):
                        // a leading : / = before
                        // the root (:{...} /
                        // ={...} / =>{...})
                        // poisons every parent
                        // like ]{ / ,{ — it only
                        // poisoned parent 0 and
                        // the array stamp ranked
                        // fresh.
                        noteOutsideRoot()
                        val top = frames.lastOrNull()
                        if (top != null &&
                            top.first == '{' &&
                            top.second == 1
                        ) {
                            var m = skipWsFrom(v + 1)
                            if (c == '=' &&
                                m < limit &&
                                raw[m] == '>'
                            ) {
                                m = skipWsFrom(m + 1)
                            }
                            setFrameState(2)
                            v = m
                        } else {
                            poison()
                            v++
                        }
                    }
                    !isLiteralDelimiter(c) -> {
                        noteOutsideRoot()
                        val e = numericTokenEnd(v)
                        tokenDone()
                        v = e
                    }
                    else -> {
                        noteOutsideRoot()
                        poison()
                        v++
                    }
                }
            }
            if (frames.isNotEmpty() &&
                limit >= raw.length
            ) {
                val openParents = frames
                    .map { it.third }
                    .filter { it > 0 }
                if (openParents.isEmpty()) {
                    poisoned.add(0)
                } else {
                    poisoned.addAll(openParents)
                }
            }
            for (field in fields) {
                val byParent =
                    lastByParent[field] ?: continue
                if (leadingGarbage ||
                    trailingGarbage
                ) {
                    for (pid in byParent.keys) {
                        byParent[pid] = 0L
                    }
                }
                for (pid in poisoned) {
                    if (byParent.containsKey(pid)) {
                        byParent[pid] = 0L
                    }
                }
            }
        }
        // Cluster B fix: every requested field
        // reads 0 when never recorded (leading
        // garbage shifted the field out of
        // fieldDepth, so no record landed and
        // callers saw null, not the poisoned 0
        // the malformed-parent rule promises).
        return fields.associateWith { field ->
            lastByParent[field]?.values
                ?.maxOrNull() ?: 0L
        }
    }

    // Round 40 Area C (NEW7): [plainAnnouncementIds]
    // lists hold bare announcement ids (pending
    // deletes), unlike tombstone/retry entries
    // (escaped id:version / retry keys). A stored
    // corrupt plain id ("a/b", ".", "..", "__x__" —
    // written before the entry guards, or hand-
    // edited) survived read, replayed
    // document("a/b") which throws forever, was
    // never removed, and held a cap slot. Plain
    // reads filter invalid ids BEFORE the cap (the
    // slot frees) and quarantine the raw aside;
    // the next write persists only valid ids.
    // Round 41 Area C (NEW6): [versionedAnnouncementIds]
    // lists hold tombstone entries (escaped
    // id[:version]) — the same filter-before-cap +
    // quarantine pattern, judged by
    // isValidVersionedAnnouncementEntry (storable id,
    // bounded version), so a corrupt entry never
    // holds a cap slot or evicts a real tombstone.
    private fun isAcceptableEntry(
        entry: String,
        plainAnnouncementIds: Boolean,
        versionedAnnouncementIds: Boolean
    ): Boolean =
        entry.isNotEmpty() && entry.length <= MAX_ID_CHARS &&
            (!plainAnnouncementIds ||
                isStorableAnnouncementId(entry)) &&
            (!versionedAnnouncementIds ||
                isValidVersionedAnnouncementEntry(entry))

    fun read(
        prefs: SharedPreferences,
        key: String,
        maxSize: Int = DEFAULT_MAX_IDS,
        plainAnnouncementIds: Boolean = false,
        versionedAnnouncementIds: Boolean = false
    ): List<String> {
        val raw = runCatching { prefs.all[key] }.getOrNull()
            ?: return emptyList()
        return readRaw(
            prefs, key, raw, maxSize,
            plainAnnouncementIds, versionedAnnouncementIds
        )
    }

    // Round 45 Area C: snapshot-fed twin of read —
    // a caller that already holds one prefs.all
    // snapshot (allKnown tray sweep) must not pay a
    // fresh full-map copy per slot.
    internal fun readRaw(
        prefs: SharedPreferences,
        key: String,
        raw: Any,
        maxSize: Int = DEFAULT_MAX_IDS,
        plainAnnouncementIds: Boolean = false,
        versionedAnnouncementIds: Boolean = false
    ): List<String> {
        val cap = maxSize.coerceAtLeast(0)
        // Round 42 Area C (F24): cap BEFORE scan — a
        // corrupt mega list is judged from a bounded
        // newest window, never materialised whole
        // on every read. Oversized raw quarantines
        // once (marker-guarded preserve).
        val scanWindow = cap * 8 + 64
        var oversized = false
        val parsed: List<String>? = when (raw) {
            is Set<*> -> {
                oversized = raw.size > scanWindow
                raw.asSequence()
                    .filterIsInstance<String>()
                    .take(scanWindow).toList()
            }
            is String -> {
                if (raw.isBlank()) {
                    emptyList()
                } else if (raw.length >
                    scanWindow *
                    (MAX_ID_CHARS + 8)
                ) {
                    oversized = true
                    null
                } else {
                    try {
                        val arr = JSONArray(raw)
                        oversized = arr.length() > scanWindow
                        buildList {
                            val from = maxOf(
                                0, arr.length() - scanWindow
                            )
                            for (i in from until arr.length()) {
                                (arr.opt(i) as? String)
                                    ?.let { add(it) }
                            }
                        }
                    } catch (_: Exception) {
                        null
                    } catch (_: StackOverflowError) {
                        null
                    }
                }
            }
            else -> null
        }
        if (oversized) prefs.preserveCorruptRaw(key, raw)
        if (parsed == null) {
            // Round 36 Area C (C6): present-but-corrupt
            // is not absent. Preserve the raw aside
            // before returning empty, so the next
            // read-modify-write overwrites only the
            // corrupt slot — never the only copy of
            // the tombstones/pending deletes it held
            // (a lost tombstone resurrects a deleted
            // announcement).
            prefs.preserveCorruptRaw(key, raw)
            return emptyList()
        }
        if ((plainAnnouncementIds ||
                versionedAnnouncementIds) &&
            parsed.any {
                it.isNotEmpty() &&
                    !isAcceptableEntry(
                        it, plainAnnouncementIds,
                        versionedAnnouncementIds
                    )
            }
        ) {
            prefs.preserveCorruptRaw(key, raw)
        }
        // Round 42 Area C (F13): versioned entries
        // canonicalise before cap/dedupe, so
        // id:00123 and id:123 share one slot.
        val bounded = parsed.mapNotNull { entry ->
            val canonical = if (versionedAnnouncementIds) {
                canonicalVersionedAnnouncementEntry(entry)
            } else entry
            canonical?.takeIf {
                isAcceptableEntry(
                    it, plainAnnouncementIds,
                    versionedAnnouncementIds
                )
            }
        }
        // Dedupe keeping the newest position.
        val seen = HashSet<String>()
        val deduped = bounded.asReversed()
            .filter { seen.add(it) }.asReversed()
        return if (deduped.size <= cap) {
            deduped
        } else {
            deduped.takeLast(cap)
        }
    }

    fun write(
        editor: SharedPreferences.Editor,
        key: String,
        ids: List<String>,
        maxSize: Int = DEFAULT_MAX_IDS,
        plainAnnouncementIds: Boolean = false,
        versionedAnnouncementIds: Boolean = false
    ) {
        val bounded = ids
            .takeLast(maxSize.coerceAtLeast(0) * 8 + 64)
            .mapNotNull { entry ->
                val canonical =
                    if (versionedAnnouncementIds) {
                        canonicalVersionedAnnouncementEntry(
                            entry
                        )
                    } else entry
                canonical?.takeIf {
                    isAcceptableEntry(
                        it, plainAnnouncementIds,
                        versionedAnnouncementIds
                    )
                }
            }
        val seen = HashSet<String>()
        val deduped = bounded.asReversed()
            .filter { seen.add(it) }.asReversed()
            .takeLast(maxSize.coerceAtLeast(0))
        val arr = JSONArray()
        deduped.forEach { arr.put(it) }
        editor.putString(key, arr.toString())
    }

    /** Append [id] (no-op if present), evicting oldest-first past [maxSize]. */
    fun addBounded(
        prefs: SharedPreferences,
        key: String,
        id: String,
        maxSize: Int,
        syncCommit: Boolean = false,
        plainAnnouncementIds: Boolean = false,
        versionedAnnouncementIds: Boolean = false
    ): List<String> {
        val current = read(
            prefs, key, maxSize, plainAnnouncementIds,
            versionedAnnouncementIds
        ).toMutableList()
        val canonicalId = if (versionedAnnouncementIds) {
            canonicalVersionedAnnouncementEntry(id)
        } else id
        if (canonicalId != null &&
            isAcceptableEntry(
                canonicalId, plainAnnouncementIds,
                versionedAnnouncementIds
            ) &&
            canonicalId !in current
        ) {
            current.add(canonicalId)
            // Round 42 Area C (F13/F24): one bounded
            // trim, never removeAt(0) in a loop.
            val excess = current.size -
                maxSize.coerceAtLeast(0)
            if (excess > 0) {
                current.subList(0, excess).clear()
            }
        }
        val editor = prefs.edit()
        write(
            editor, key, current, maxSize,
            plainAnnouncementIds,
            versionedAnnouncementIds
        )
        if (syncCommit) editor.commit() else editor.apply()
        return current
    }
}

/** Round 42 Area C (F20): one alias normaliser —
 * case, underscores, hyphens and spaces never
 * change which action a producer named. */
internal fun normaliseButtonActionAlias(raw: String?): String? =
    raw?.trim()?.lowercase(Locale.US)
        ?.replace("_", "")?.replace("-", "")
        ?.replace(" ", "")
        ?.takeIf { it.isNotEmpty() }

internal val RECOGNISED_BUTTON_ACTION_ALIASES = setOf(
    "none", "dismiss", "close", "update", "updateapp",
    "appupdate", "share", "shareapp", "appshare",
    "link", "url", "openlink", "openurl", "website",
    "download", "linkurl"
)

enum class AnnouncementAction(val wireValue: String) {
    NONE("none"),
    UPDATE("update"),
    SHARE("share"),
    LINK("link");

    companion object {
        fun fromString(raw: String?): AnnouncementAction {
            // Round 42 Area C (F20): producer aliases
            // map onto the existing actions where the
            // meaning is unambiguous; dismiss/close
            // read as explicit none (no button — the
            // dialog's own close stays), never a link.
            return when (normaliseButtonActionAlias(raw)) {
                "update", "updateapp", "appupdate" -> UPDATE
                "share", "shareapp", "appshare" -> SHARE
                "link", "url", "openlink", "openurl",
                "website", "download", "linkurl" -> LINK
                else -> NONE
            }
        }
    }
}

enum class AnnouncementAudience(val wireValue: String) {
    ALL("all"),
    INCOMPLETE_DAILY_TARGET("incomplete_today"),
    INACTIVE_DAYS("inactive_days"),
    // Round 1 Area C: an unrecognised audience value (typo, new
    // server value this build does not know) fails CLOSED — it used
    // to fall back to ALL, so a targeted announcement went to
    // everyone. Never created by the owner form; never eligible.
    UNKNOWN("unknown");

    companion object {
        fun fromString(raw: String?): AnnouncementAudience {
            // Round 42 Area C (F17/F23): alias forms
            // normalise (-/space -> _) and an overlong
            // value is unknown, never scanned whole.
            if (raw != null && raw.length > 64) {
                return UNKNOWN
            }
            return when (
                raw?.trim()?.lowercase(Locale.US)
                    ?.replace('-', '_')?.replace(' ', '_')
            ) {
                // Missing/blank keeps the legacy meaning: docs written
                // before targeting existed are for everyone.
                null, "", "all", "everyone", "everybody",
                "all_users", "allusers", "public" -> ALL

                "incomplete_today",
                "incomplete_daily_target",
                "incomplete_target",
                "target_incomplete",
                "not_completed_today",
                "incomplete", "target_not_completed",
                "daily_target_incomplete" ->
                    INCOMPLETE_DAILY_TARGET

                "inactive_days",
                "inactive",
                "not_opened_in_days",
                "inactive_for_days",
                "inactive_users", "not_active" ->
                    INACTIVE_DAYS

                else -> UNKNOWN
            }
        }
    }
}

// Round 4 Area C (P3): the action the user actually SAW on an
// unconfirmed direct popup, queued until live confirmation. The
// queued tap may only execute when the confirmed announcement
// still carries exactly this action/button/link — an edit landing
// between the tap and the fetch must not silently swap the
// destination the user agreed to open.
data class SeenAnnouncementAction(
    val announcementId: String,
    val action: AnnouncementAction,
    val buttonText: String?,
    val buttonUrl: String?
) {
    fun matches(item: AnnouncementItem): Boolean =
        item.id == announcementId &&
            item.buttonAction == action &&
            item.buttonText?.trim() == buttonText?.trim() &&
            item.buttonUrl?.trim() == buttonUrl?.trim()

    companion object {
        fun from(item: AnnouncementItem): SeenAnnouncementAction =
            SeenAnnouncementAction(item.id, item.buttonAction, item.buttonText, item.buttonUrl)
    }
}

data class AnnouncementAudienceContext(
    val todayCount: Long = 0L,
    val dailyTarget: Int = 2600,
    val lastActiveAtMillis: Long = 0L,
    val latestActiveDateKey: String? = null
)

object AnnouncementOwnerConfig {
    private const val PREFS_NAME = "one_crore_owner_prefs"

    val DEFAULT_OWNER_EMAILS = setOf(
        "1croresupport@gmail.com",
        "mrmudasir1269@gmail.com"
    )

    // Fix 176 (Round 10 L5-P3-6): this test override used to be a public
    // mutable var that any production code could set to bypass owner gating.
    // It is now debug-only twice over: writes are a no-op in release builds,
    // and the reads below ignore it unless BuildConfig.DEBUG. No production
    // caller sets it today; in release it can never make a non-owner an owner.
    @Volatile
    var ownerOverrideForTest: Boolean? = null
        set(value) {
            if (BuildConfig.DEBUG) field = value
        }

    fun isOwnerAccount(email: String?): Boolean {
        if (BuildConfig.DEBUG) ownerOverrideForTest?.let { return it }
        val clean = email?.trim()?.lowercase(Locale.US).orEmpty()
        return clean in DEFAULT_OWNER_EMAILS
    }

    // Fix 117 (Round 6 A-P3-12): owner gating is the email list only.
    // The old owner_tools_unlocked flag + setter had zero callers but
    // bypassed the email check if any future code called it — deleted.
    fun isOwnerUnlocked(context: Context, email: String?): Boolean {
        if (BuildConfig.DEBUG) ownerOverrideForTest?.let { return it }
        return isOwnerAccount(email)
    }

    fun resetForTest(context: Context) {
        ownerOverrideForTest = null
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }
}

// Round 13 Area C (P3-2): announcement text is bounded at
// EVERY entry point — the owner form, the cloud/FCM parser
// and the tray helper. Before, a mega title/body/button/URL
// (console edit, hostile doc, paste accident) was stored,
// re-serialized into prefs/history/intents and rendered
// whole. URLs over the cap are dropped, never truncated
// into a different link.
internal const val MAX_ANNOUNCEMENT_TITLE_LENGTH = 200
internal const val MAX_ANNOUNCEMENT_BODY_LENGTH = 4_000
internal const val MAX_ANNOUNCEMENT_BUTTON_LENGTH = 40
internal const val MAX_ANNOUNCEMENT_URL_LENGTH = 2_048

/**
 * Round 40 Area C (NEW9): percent-encode the
 * non-ASCII characters of a URL's path / query /
 * fragment (an IRI — https://ur.wikipedia.org/wiki/پاکستان),
 * UTF-8 byte by byte. java.net.URI is ASCII-only,
 * so every validator rejected such links whole
 * and the linkify match (which keeps non-ASCII
 * path letters) rendered dead. The authority is
 * NEVER encoded: a non-ASCII host is not a host
 * this app opens (strict ASCII labels below), so
 * it returns null. ASCII text — existing %XX
 * escapes included — passes through untouched.
 * Storage/display keep the original IRI; only
 * validation and opening use the encoded form.
 */
internal fun percentEncodeNonAsciiUrlSuffix(
    url: String
): String? {
    val clean = url.trim()
    val authorityStart = clean.indexOf("://")
        .takeIf { it >= 0 }?.plus(3) ?: return null
    var authorityEnd = clean.length
    for (i in authorityStart until clean.length) {
        if (clean[i] == '/' || clean[i] == '?' ||
            clean[i] == '#'
        ) {
            authorityEnd = i
            break
        }
    }
    if (clean.substring(authorityStart, authorityEnd)
            .any { it.code > 127 }
    ) return null
    val out = StringBuilder(clean.length)
    out.append(clean, 0, authorityEnd)
    var i = authorityEnd
    while (i < clean.length) {
        val codePoint = Character.codePointAt(clean, i)
        if (codePoint <= 127) {
            out.append(clean[i])
            i++
        } else {
            val bytes = String(
                Character.toChars(codePoint)
            ).toByteArray(Charsets.UTF_8)
            for (byte in bytes) {
                out.append('%')
                out.append(
                    "%02X".format(byte.toInt() and 0xFF)
                )
            }
            i += Character.charCount(codePoint)
        }
    }
    return out.toString()
}

/**
 * Round 41 Area C (NEW5): bidi embedding/override
 * (U+202A-U+202E) and isolate (U+2066-U+2069)
 * controls, the Mongolian vowel separator
 * (U+180E) and interlinear annotation anchors
 * (U+FFF9-U+FFFB) reorder or hide the DISPLAYED
 * URL text — a button/banner link can read as a
 * trusted host while opening another path. The
 * linkify stop class excluded the older format
 * ranges (U+200B-U+200F, U+2060-U+2064,
 * U+206A-U+206F) but not these, and both https
 * validators percent-encoded them into the path
 * and accepted. Both validators reject them
 * outright now; the linkify match stops before
 * them too.
 */
/**
 * Round 51 Area C (F7): ONE invisible/format
 * predicate for the URL validator, the linkify
 * stop class and the label strip. The Cf class
 * judges GENERALLY (Character.FORMAT) — tag
 * characters U+E0001 / U+E0020-U+E007F rode a
 * URL path through linkify and the validator
 * and percent-encoded into the opened path
 * (displayed vs destination differed), and
 * U+070F / U+0890 / U+0891 / U+08E2 stayed in
 * QaConfig/Gemini labels, while their Cf kin
 * already rejected/stripped. ZWNJ/ZWJ are Cf
 * and already stripped from labels by owner
 * decision, so the general class changes no
 * legit label; in a URL every Cf rejects.
 * The non-Cf invisibles stay enumerated:
 * Mongolian free variation selectors
 * U+180B-U+180D, Arabic honorific marks
 * U+0610-U+0615, the unassigned U+2065,
 * grapheme joiner, Hangul fillers, specials
 * and variation selectors.
 */
internal fun isInvisibleFormatCodePoint(
    cp: Int
): Boolean {
    val type = Character.getType(cp)
    // Round 53 Area C (F10): a lone
        // surrogate (Cs) is invisible in the
        // display and percent-encodes to a
        // replacement in the destination —
        // displayed != destination. The
        // validator rejects it, labels strip
        // it, linkify stops before it. A
        // valid pair judges as its code
        // point, never Cs.
    return type == Character.SURROGATE.toInt() ||
        type == Character.FORMAT.toInt() ||
        // Round 54 Area A (F1): ANY unassigned
        // (Cn) code point, not only the tag
        // plane. The URL judge already refused
        // Cn generally (Round 52), but the
        // label strip kept it: a Cn-only alias
        // (U+0378) survived firstClean as
        // "non-empty" and shadowed the real
        // heading / button label / tray text /
        // versionName / emptyState beside it,
        // rendering as an invisible label.
        // ONE predicate now decides both the
        // strip and every judge built on it.
        // Assigned supplementary letters and
        // emoji stay (their type is assigned);
        // the judged tradeoff is that a code
        // point assigned only in a NEWER
        // Unicode than this runtime knows also
        // strips from cloud labels — an
        // invisible-on-this-phone glyph is
        // never a real label here.
        type == Character.UNASSIGNED.toInt() ||
        cp == 0x034F || cp == 0x115F ||
        cp == 0x1160 || cp == 0x3164 ||
        cp == 0xFFA0 || cp == 0x2065 ||
        // Round 57 Area A F1: Mongolian FVS4
        // U+180F + Khmer inherent vowels
        // U+17B4/U+17B5 (Mn) embedded in a
        // label/URL rode through — same ONE
        // class as the name predicate.
        cp in 0x180B..0x180D || cp == 0x180F ||
        cp in 0x17B4..0x17B5 ||
        cp in 0x0610..0x0615 ||
        cp in 0xFE00..0xFE0F ||
        cp in 0xFFF0..0xFFFC ||
        cp in 0xE0100..0xE01EF ||
        // Round 52 Area C (F7): the whole tag
        // plane U+E0000-U+E0FFF — the assigned
        // tag chars are Cf (above) and the
        // unassigned kin are Cn (above); the
        // plane stays named so no future
        // assigned tag-plane char rides a URL
        // path / label like them.
        cp in 0xE0000..0xE0FFF
}

internal fun containsUrlBidiControl(url: String): Boolean {
    // Round 42 Area C (F6): the WHOLE invisible /
    // format-control class, not only bidi embeds:
    // Arabic letter mark, LRM/RLM, word joiner and
    // invisible operators, BOM/ZWNBSP, soft hyphen,
    // combining grapheme joiner, Hangul fillers,
    // specials/annotation anchors and variation
    // selectors all hide or reorder displayed URL
    // text and percent-encoded into an opened path.
    // One predicate for announcement, Ask,
    // preservable-http and linkify surfaces:
    // reject, never encode.
    // Round 54 Area A (F1): the judge is the ONE
    // predicate alone — Cn included there, so the
    // URL reject and the label strip below can
    // never drift apart again (the gate saw Cn
    // while the strip loop kept it).
    var i = 0
    while (i < url.length) {
        val cp = Character.codePointAt(url, i)
        // Round 54 Area C (F9): private-use
        // (Co) rejects in a URL — it renders
        // as an arbitrary/invisible glyph
        // while the destination percent-
        // encodes it, displayed != opened.
        // Labels keep Co (icon fonts); only
        // the URL judge refuses it.
        if (isInvisibleFormatCodePoint(cp) ||
            Character.getType(cp) ==
            Character.PRIVATE_USE.toInt() ||
            // Round 55 Area C (F9): bracket
            // ornaments ❨-❵ (U+2768-U+2775)
            // reject in a URL like Co — they
            // are display wrapping, never a
            // destination character.
            cp in 0x2768..0x2775 ||
            // Round 56 Area C (F9): ⦗
            // (U+2987), ⸢ (U+2E22) and ⸨
            // (U+2E28) reject the same way.
            cp == 0x2987 || cp == 0x2E22 ||
            cp == 0x2E28 ||
            // Round 57 Area C (F9): the
            // closers ⦘⸣⸩ and ⟦⟧⟨⟩⦃⦄⁅⁆
            // reject the same way (linkify
            // stops before them too).
            cp == 0x2988 || cp == 0x2E23 ||
            cp == 0x2E29 || cp == 0x27E6 ||
            cp == 0x27E7 || cp == 0x27E8 ||
            cp == 0x27E9 || cp == 0x2983 ||
            cp == 0x2984 || cp == 0x2045 ||
            cp == 0x2046 ||
            // Round 58 Area C (F2): every
            // remaining SHARED_BRACKET_PAIRS
            // bracket rejects the same way —
            // ⟪⟫ (27EA/B), ⦅⦆ (2985/6),
            // ⦉-⦖ (2989-2996), ⦙⦚
            // (2999/A), ⌈⌉⌊⌋ (2308-230B),
            // ⸂⸃⸄⸅ (2E02-2E05), ⸉⸊
            // (2E09/A), ⸌⸍ (2E0C/D),
            // ⸜⸝ (2E1C/D), ⸠⸡ (2E20/1)
            // and ﴾﴿ (FD3E/F) rode a URL
            // path and percent-encoded into
            // the destination while the
            // hawala table wrapped in them.
            // Round 58 (F12): the new
            // hawala brackets ⦗⦘ (2997/8),
            // ⸤-⸧ (2E24-27), ⧘⧙
            // (29D8/9), ⧼⧽ (29FC/FD),
            // ⟅⟆ (27C5/6), ᚛᚜
            // (169B/C) reject likewise.
            cp in 0x27EA..0x27EB ||
            cp in 0x2985..0x2986 ||
            cp in 0x2989..0x299A ||
            cp in 0x2308..0x230B ||
            cp in 0x2E02..0x2E05 ||
            cp in 0x2E09..0x2E0A ||
            cp in 0x2E0C..0x2E0D ||
            cp in 0x2E1C..0x2E1D ||
            cp in 0x2E20..0x2E21 ||
            cp in 0xFD3E..0xFD3F ||
            cp in 0x2E24..0x2E27 ||
            cp in 0x29D8..0x29D9 ||
            cp in 0x29FC..0x29FD ||
            cp in 0x27C5..0x27C6 ||
            cp in 0x169B..0x169C ||
            // Round 59 Area C (F2): the
            // shared hawala brackets
            // ⟬⟭ (27EC/D), ⁽⁾ (207D/E)
            // and ₍₎ (208D/E) rode a URL
            // path while linkify/hawala
            // stopped/wrapped at them,
            // and the older fullwidth /
            // corner / guillemet pairs
            // （）【】«»〈〉‹›﹙﹚ (FF08/9,
            // 3010/1, 00AB/B, 3008/9,
            // 2039/A, FE59/A) were
            // accepted here while
            // linkify stopped. Every
            // remaining non-ASCII shared
            // pair rejects, plus the new
            // 〈〉 ⟮⟯ ⧚⧛ ⹕-⹜ and the
            // vertical FE35-FE48 forms.
            // ASCII ()[]{} stay: () is a
            // real path char, [] the
            // IPv6 host form.
            cp in 0x27EC..0x27ED ||
            cp in 0x207D..0x207E ||
            cp in 0x208D..0x208E ||
            cp in 0xFF08..0xFF09 ||
            cp == 0xFF3B || cp == 0xFF3D ||
            cp == 0xFF5B || cp == 0xFF5D ||
            cp in 0x3010..0x3011 ||
            cp in 0x00AB..0x00BB ||
            cp in 0x3008..0x3009 ||
            cp in 0x300A..0x300B ||
            cp in 0x300C..0x300D ||
            cp in 0x3014..0x3015 ||
            cp in 0x2039..0x203A ||
            cp in 0x3016..0x3017 ||
            cp in 0x3018..0x3019 ||
            cp in 0x301A..0x301B ||
            cp in 0xFF62..0xFF63 ||
            cp in 0x300E..0x300F ||
            cp in 0xFF5F..0xFF60 ||
            cp in 0x201C..0x201D ||
            cp in 0x2018..0x2019 ||
            cp in 0xFE59..0xFE5E ||
            cp in 0x2329..0x232A ||
            cp in 0x27EE..0x27EF ||
            cp in 0x29DA..0x29DB ||
            cp in 0x2E55..0x2E5C ||
            cp in 0xFE35..0xFE48 ||
            // Round 60 Area C (F2): ︗︘
            // (FE17/18), 〝〞 (301D/E),
            // ‚„ (201A/E) and ⹂ (2E42)
            // reject like the rest.
            cp in 0xFE17..0xFE18 ||
            cp in 0x301D..0x301E ||
            cp == 0x201A || cp == 0x201E ||
            cp == 0x2E42 ||
            // Round 61 Area C (F2):
            // \u201B / \u201F / \u301F
            // reject like the rest.
            cp == 0x201B || cp == 0x201F ||
            cp == 0x301F ||
            // Round 62 Area C (F2):
            // \u275B-\u2760 ornament
            // quotes reject like the
            // rest.
            // Round 63 Area C (F2):
            // \u2761-\u2767 ornament /
            // heart dingbats reject
            // like the rest (linkify
            // stops there too; they
            // are no bracket pair, so
            // no hawala wrap).
            cp in 0x275B..0x2767 ||
            // Round 64 Area C (F1):
            // Tibetan brackets
            // \u0F3A-\u0F3D reject like
            // the rest (linkify stops
            // there; hawala wraps).
            cp in 0x0F3A..0x0F3D
        ) {
            return true
        }
        i += Character.charCount(cp)
    }
    return false
}

/** Display-label twin of the URL predicate: strip
 * the same invisible/format/unassigned class from
 * short config/Gemini/announcement/update labels
 * instead of rejecting. Every label surface
 * (announcement title/body/button/author, tray
 * and launch extras, milestone button, history
 * borrow-body, update versionName/changelog,
 * QaConfig emptyState/share/website/instructions,
 * Gemini terms/titles/ids) routes through here
 * or firstClean*, so a Cn-only value cleans to
 * empty and its fallback/alias/default wins. */
internal fun stripUrlFormatControls(text: String): String {
    if (!containsUrlBidiControl(text)) return text
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val cp = Character.codePointAt(text, i)
        val len = Character.charCount(cp)
        if (!isInvisibleFormatCodePoint(cp)) {
            out.append(text, i, i + len)
        }
        i += len
    }
    return out.toString()
}

/**
 * Round 52 Area A (P4): single-line twin of the
 * strip above. ISO controls (Cc: newline, tab,
 * BEL, NEL, DEL...) and the Unicode line/paragraph
 * separators are not Cf, so they survived
 * stripUrlFormatControls into one-line labels
 * (config pill/share text, update version name,
 * announcement title/button): the pill truncated
 * visually at maxLines=1 while TalkBack spoke the
 * whole multi-line value. Each control/separator
 * becomes a space — never a bare strip, so
 * "Visit\nNow" reads "Visit Now", not
 * "VisitNow" — space runs collapse and the ends
 * trim. Text with no control/separator is
 * returned byte-identical (legit spacing kept).
 * Multiline surfaces (changelog, announcement
 * body, config instructions) never call this.
 */
internal fun singleLineDisplayText(text: String): String {
    var needsClean = false
    var i = 0
    while (i < text.length) {
        val cp = Character.codePointAt(text, i)
        val type = Character.getType(cp)
        if (type == Character.CONTROL.toInt() ||
            type == Character.LINE_SEPARATOR.toInt() ||
            type == Character.PARAGRAPH_SEPARATOR.toInt()
        ) {
            needsClean = true
            break
        }
        i += Character.charCount(cp)
    }
    if (!needsClean) return text
    val out = StringBuilder(text.length)
    i = 0
    var lastWasSpace = true
    while (i < text.length) {
        val cp = Character.codePointAt(text, i)
        val len = Character.charCount(cp)
        val type = Character.getType(cp)
        if (type == Character.CONTROL.toInt() ||
            type == Character.LINE_SEPARATOR.toInt() ||
            type == Character.PARAGRAPH_SEPARATOR.toInt() ||
            cp == ' '.code
        ) {
            if (!lastWasSpace) {
                out.append(' ')
                lastWasSpace = true
            }
        } else {
            out.append(text, i, i + len)
            lastWasSpace = false
        }
        i += len
    }
    if (out.isNotEmpty() && out.last() == ' ') {
        out.deleteCharAt(out.length - 1)
    }
    return out.toString()
}

/** The encoded form to actually open/load, or null
 * when [url] is not a valid https link. */
internal fun httpsUrlForOpening(url: String): String? =
    boundedTrimmedSpanOrNull(
        url, MAX_ANNOUNCEMENT_URL_LENGTH
    )?.takeIf { isValidHttpUrlWithHost(it) }
        ?.let { percentEncodeNonAsciiUrlSuffix(it) }

/**
 * Round 13 Area C (P3-11): a link is valid only with a real
 * host. The old startsWith check accepted "https://" alone
 * and "https://exa mple" — dead buttons and broken banner
 * fetches. Scheme + parseable URI + non-blank host, bounded.
 *
 * Round 16 Area C (P3-6): STRICT https, and userinfo is
 * rejected. http:// was accepted before (owner policy); a
 * plain-http button/banner/body link is a downgrade and
 * cleartext fetch, and "https://trusted.example@evil.example"
 * displays as the trusted host while opening the evil one —
 * URI.host already resolves past the userinfo, so it must be
 * refused outright. Every announcement URL surface (parser
 * button/image, owner form, tray intent, milestone, LINK
 * execution, body linkify) routes through here.
 *
 * Round 28 Area C (P3): the same two gaps the Ask-link
 * validator (isAllowedAskLink) already closes — an EMPTY
 * userinfo ("https://@example.com/x", userInfo == "") slipped
 * the isNullOrEmpty check, and the port was unbounded
 * (":99999" / ":0" passed, dead or wrong-destination taps).
 * Any userinfo at all is refused, and a present port must
 * be 1..65535. A stored link with a bad port/empty userinfo
 * simply becomes non-openable (no dead button), like http.
 */
internal fun isValidHttpUrlWithHost(url: String): Boolean {
    // Round 43 Area C: span-judged before any
    // trim copy (padded-valid kept, mega refused).
    val clean = boundedTrimmedSpanOrNull(
        url, MAX_ANNOUNCEMENT_URL_LENGTH
    ) ?: return false
    if (clean.any { it.isWhitespace() || it.isISOControl() }) return false
    // Round 41 Area C (NEW5): bidi controls spoof
    // the displayed destination (see
    // containsUrlBidiControl) — button/banner/body
    // links carrying one never open.
    if (containsUrlBidiControl(clean)) return false
    if (!clean.startsWith("https://", ignoreCase = true)) return false
    // Round 42 Area C (F25): nested scheme in the
    // authority (https://https://evil.example)
    // never opens — the displayed host is a lie.
    val afterScheme = clean.substring(8)
    if (afterScheme.startsWith("https://", true) ||
        afterScheme.startsWith("http://", true)
    ) return false
    // Round 33 Area C (P4-5): no backslash anywhere,
    // like the Ask validator — browsers treat it as a
    // path separator, so the opened destination can
    // differ from the parsed one.
    if ('\\' in clean) return false
    // Round 40 Area C (NEW9): judge the encoded
    // form — a non-ASCII path/query/fragment is a
    // real IRI, a non-ASCII host still fails.
    val encoded = percentEncodeNonAsciiUrlSuffix(clean)
        ?: return false
    val uri = runCatching { java.net.URI(encoded) }.getOrNull() ?: return false
    if (uri.userInfo != null) return false
    if (uri.port != -1 && uri.port !in 1..65535) return false
    // Round 33 Area C (P4-5): host LABELS validated,
    // ported from the Ask validator (isAllowedAskLink)
    // — "https://a..b", "https://-bad-.com" and the
    // single label "https://com" passed the non-blank
    // host check and rendered as dead/wrong buttons.
    return hasValidHttpsHostLabels(uri.host)
}

/**
 * Round 33 Area C (P4-5): the ONE host-label rule both
 * https validators share (announcement URLs here, Ask
 * links in isAllowedAskLink): at least two labels, each
 * 1..63 chars of [a-z0-9] with interior hyphens only,
 * total <= 253, no leading/trailing dot, and a final
 * label that is a real TLD (letters, 2+) or an IPv4
 * tail. [host] is the URI-parsed host (null = no host).
 */
internal fun hasValidHttpsHostLabels(host: String?): Boolean {
    // Round 42 Area C (F18): private/reserved/
    // invalid numeric hosts are refused — an
    // announcement/Ask link must never point the
    // phone at loopback, LAN or odd inet_aton
    // forms (127.1, 0177.0.0.1, 0x7f.0.0.1,
    // 999.999.999.999, numeric TLD). Decisions:
    // a single trailing root dot on a DNS name is
    // ACCEPTED (legit FQDN form); a public IPv6
    // literal is ACCEPTED, loopback/link-local/
    // ULA/multicast/documentation/mapped-private
    // IPv6 refused. Punycode (xn--) stays allowed
    // — rejecting it would break legit IDN hosts;
    // homograph policy is an owner call.
    var cleanHost = host?.lowercase(Locale.US)
        ?: return false
    if (cleanHost.startsWith("[") &&
        cleanHost.endsWith("]")
    ) {
        cleanHost = cleanHost.substring(
            1, cleanHost.length - 1
        )
    }
    if (':' in cleanHost) return isPublicIpv6Host(cleanHost)
    if (cleanHost.endsWith(".") &&
        !cleanHost.endsWith("..")
    ) {
        cleanHost = cleanHost.dropLast(1)
    }
    if (cleanHost.isEmpty() || cleanHost.length > 253 ||
        cleanHost.startsWith(".") ||
        cleanHost.endsWith(".")
    ) {
        return false
    }
    val labels = cleanHost.split(".")
    if (labels.size < 2) return false
    val labelPattern = Regex("[a-z0-9]([a-z0-9-]*[a-z0-9])?")
    if (labels.any {
            it.isEmpty() || it.length > 63 ||
                !labelPattern.matches(it)
        }
    ) {
        return false
    }
    // Any numeric-ish label set is an IP form, not
    // a DNS name: only a canonical public dotted
    // quad passes (no leading zeros, no hex/octal,
    // no short forms, no out-of-range octets).
    val numericish = labels.all { label ->
        label.all { it.isDigit() } ||
            label.startsWith("0x")
    }
    if (numericish) {
        if (labels.size != 4) return false
        val octets = labels.map { label ->
            if (label.length > 1 &&
                label.startsWith("0")
            ) return false
            label.toIntOrNull()?.takeIf { it in 0..255 }
                ?: return false
        }
        return isPublicIpv4(octets)
    }
    val last = labels.last()
    // Numeric or hex-looking TLD is an odd-IP tail,
    // never a DNS name.
    if (last.all { it.isDigit() } ||
        last.startsWith("0x")
    ) return false
    return last.length >= 2 &&
        last.all { it in 'a'..'z' }
}

internal fun isPublicIpv4(octets: List<Int>): Boolean {
    if (octets.size != 4) return false
    val a = octets[0]; val b = octets[1]; val c = octets[2]
    // IANA IPv4 special-purpose registry, exact
    // prefixes (Round 45 audit, Round 46 exact):
    // 0/8, 10/8, 100.64/10, 127/8, 169.254/16,
    // 172.16/12, 192.0.0/24 (IETF protocol
    // assignments incl. the /29 + anycast /32s)
    // + 192.0.2/24 TEST-NET-1, AS112-v4
    // 192.31.196/24, AMT 192.52.193/24,
    // deprecated 6to4 relay 192.88.99/24,
    // 192.168/16, direct-delegation AS112
    // 192.175.48/24, benchmarking 198.18/15,
    // TEST-NET-2 198.51.100/24, TEST-NET-3
    // 203.0.113/24, multicast/reserved/
    // broadcast 224/4+. The Round 45 /16
    // shortcuts refused public 192.0.1.1,
    // 192.88.1.1, 198.51.1.1 and 203.0.1.1
    // whole — only the named /24s are special.
    return when {
        a == 0 || a == 10 || a == 127 -> false
        a == 100 && b in 64..127 -> false
        a == 169 && b == 254 -> false
        a == 172 && b in 16..31 -> false
        a == 192 && b == 0 && (c == 0 || c == 2) ->
            false
        a == 192 && b == 31 && c == 196 -> false
        a == 192 && b == 52 && c == 193 -> false
        a == 192 && b == 88 && c == 99 -> false
        a == 192 && b == 168 -> false
        a == 192 && b == 175 && c == 48 -> false
        a == 198 && b in 18..19 -> false
        a == 198 && b == 51 && c == 100 -> false
        a == 203 && b == 0 && c == 113 -> false
        a >= 224 -> false
        else -> true
    }
}

internal fun isPublicIpv6Host(host: String): Boolean {
    val clean = host.substringBefore('%')
    if (clean.isEmpty() || clean.length > 45) return false
    // Embedded dotted-quad tail: parsed for
    // syntax + the translation prefixes below.
    var body = clean
    var embedded: List<Int>? = null
    if ('.' in clean) {
        val cut = clean.lastIndexOf(':')
        if (cut < 0) return false
        val quad = clean.substring(cut + 1).split(".")
        if (quad.size != 4) return false
        embedded = quad.map { part ->
            if (part.isEmpty() || part.length > 3 ||
                (part.length > 1 && part.startsWith("0")) ||
                !part.all { it.isDigit() }
            ) return false
            part.toIntOrNull()?.takeIf { it in 0..255 }
                ?: return false
        }
        body = clean.substring(0, cut + 1) + "0:0"
    }
    val halves = body.split("::")
    if (halves.size > 2) return false
    fun groups(part: String): List<Int>? {
        if (part.isEmpty()) return emptyList()
        return part.split(":").map { group ->
            if (group.isEmpty() || group.length > 4 ||
                !group.all {
                    it.isDigit() || it in 'a'..'f'
                }
            ) return null
            group.toIntOrNull(16) ?: return null
        }
    }
    val head = groups(halves[0]) ?: return false
    val tail = if (halves.size == 2) {
        groups(halves[1]) ?: return false
    } else emptyList()
    val total = head.size + tail.size
    if (halves.size == 1 && total != 8) return false
    if (halves.size == 2 && total > 7) return false
    val full = if (halves.size == 2) {
        head + List(8 - total) { 0 } + tail
    } else head
    if (full.all { it == 0 }) return false
    if (full.dropLast(1).all { it == 0 } &&
        full.last() == 1
    ) return false
    val first = full[0]
    if (first and 0xFFC0 == 0xFE80) return false
    if (first and 0xFE00 == 0xFC00) return false
    if (first and 0xFF00 == 0xFF00) return false
    // Round 43 Area C: the rest of the special-
    // purpose registry — site-local fec0::/10,
    // discard 100::/64, the IETF block
    // 2001::/23 (Teredo 2001::/32, benchmarking,
    // ORCHID, AMT/AS112 anycast), documentation
    // 2001:db8::/32 and SRv6 SIDs 5f00::/16 are
    // never a public announcement host.
    if (first and 0xFFC0 == 0xFEC0) return false
    if (first == 0x0100 && full[1] == 0 &&
        full[2] == 0 && full[3] == 0
    ) return false
    if (first == 0x2001 && full[1] < 0x0200) {
        return false
    }
    if (first == 0x2001 && full[1] == 0x0DB8) {
        return false
    }
    if (first == 0x5F00) return false
    // NAT64 well-known 64:ff9b::/96 carries an
    // embedded IPv4 in the last 32 bits (hex or
    // dotted) — judge it like the mapped form;
    // 64:ff9b:1::/48 is local-use translation,
    // refused whole. 6to4 2002::/16 embeds its
    // IPv4 in groups 1-2, judged the same.
    if (first == 0x0064 && full[1] == 0xFF9B) {
        if (full[2] == 1) return false
        if (full[2] == 0 && full[3] == 0 &&
            full[4] == 0 && full[5] == 0
        ) {
            val nat64 = embedded ?: listOf(
                full[6] shr 8, full[6] and 0xFF,
                full[7] shr 8, full[7] and 0xFF
            )
            return isPublicIpv4(nat64)
        }
        return false
    }
    if (first == 0x2002) {
        val sixTo4 = listOf(
            full[1] shr 8, full[1] and 0xFF,
            full[2] shr 8, full[2] and 0xFF
        )
        if (!isPublicIpv4(sixTo4)) return false
    }
    // IPv4-translated ::ffff:0:0/96 twin of the
    // mapped form below — embedded judged too.
    if (full.take(4).all { it == 0 } &&
        full[4] == 0xFFFF && full[5] == 0
    ) {
        val translated = embedded ?: listOf(
            full[6] shr 8, full[6] and 0xFF,
            full[7] shr 8, full[7] and 0xFF
        )
        return isPublicIpv4(translated)
    }
    if (full.take(5).all { it == 0 } &&
        full[5] == 0xFFFF
    ) {
        val mapped = embedded ?: listOf(
            full[6] shr 8, full[6] and 0xFF,
            full[7] shr 8, full[7] and 0xFF
        )
        return isPublicIpv4(mapped)
    }
    // Round 44 Area C (F5): global unicast only —
    // 2000::/3. The special-purpose refusals above
    // named individual blocks, so unallocated space
    // outside the global range (4000::1, 200::1,
    // e000::1) validated as a public host. The
    // embedded-IPv4 forms judged above (NAT64,
    // mapped, translated) are the standing
    // exceptions and already returned. Inside the
    // range, documentation 3fff::/20 is refused
    // like 2001:db8::/32.
    if (first and 0xE000 != 0x2000) return false
    if (first == 0x3FFF && full[1] <= 0x0FFF) {
        return false
    }
    // Round 46 Area C, deliberate: a GENERIC
    // global IPv6 tail is just address bits, in
    // dotted or hex form alike — only the known
    // translation prefixes above (NAT64, 6to4,
    // translated, mapped) carry IPv4 semantics
    // and judge their embedded quad. Refusing
    // 2606:4700::192.168.0.1 while accepting its
    // hex twin 2606:4700::c0a8:1 judged the
    // SPELLING, not the address.
    return true
}

/**
 * Round 18 Area C (P3-1): a pre-policy plain-http URL with a
 * real host and no userinfo is PRESERVED in storage (owner
 * data saved before the strict-https rule) but never opened
 * or loaded — every display/execution surface gates on
 * [isValidHttpUrlWithHost], and hasActionButton is false for
 * it, so no dead button is ever shown or marked acted. The
 * parser used to drop it, so preservation did not survive a
 * local/cloud round-trip and the next edit silently deleted
 * the link. Other schemes (javascript:, data:, userinfo
 * tricks) are still dropped outright. Round 28 Area C:
 * this storage-preservation check deliberately keeps the
 * looser userinfo/port rule — a preserved http link is
 * never opened (every surface gates on the strict check
 * above), and tightening here would silently DELETE the
 * owner's stored link on a round-trip instead of merely
 * keeping it non-openable.
 */
internal fun isPreservableHttpUrl(url: String): Boolean {
    val clean = boundedTrimmedSpanOrNull(
        url, MAX_ANNOUNCEMENT_URL_LENGTH
    ) ?: return false
    if (clean.any { it.isWhitespace() || it.isISOControl() }) return false
    // Round 42 Area C (F6): preservable http gets
    // the same format-control refusal — a stored
    // spoofed link must not survive to display.
    if (containsUrlBidiControl(clean)) return false
    if ('\\' in clean) return false
    if (!clean.startsWith("http://", ignoreCase = true)) return false
    val encoded = percentEncodeNonAsciiUrlSuffix(clean)
        ?: return false
    val uri = runCatching { java.net.URI(encoded) }.getOrNull() ?: return false
    if (!uri.userInfo.isNullOrEmpty()) return false
    return !uri.host.isNullOrBlank()
}

/** First alias that is a valid https URL, else the first
 * preservable pre-policy http URL (stored, never opened). */
internal fun firstStoredAnnouncementUrl(vararg values: Any?): String? =
    firstValidAnnouncementUrl(*values)
        ?: values.firstNotNullOfOrNull {
            boundedTrimmedSpanOrNull(
                it as? String, MAX_ANNOUNCEMENT_URL_LENGTH
            )?.takeIf { v -> isPreservableHttpUrl(v) }
        }

/**
 * Round 16 Area C (P3-5): the first NON-BLANK string among
 * alias fields. The old `a ?: b` chains let a present-but-
 * blank primary ("title": "") shadow a real alias
 * ("heading": "...") — the announcement parsed empty and
 * vanished. Non-string values count as absent, as before.
 */
internal fun firstNonBlankString(vararg values: Any?): String? =
    values.firstNotNullOfOrNull {
        // Round 43 Area C: bound BEFORE the trim
        // copy — every caller truncates to at most
        // the body cap, so the bounded trimmed
        // head is byte-identical downstream and a
        // mega alias never copies whole.
        (it as? String)
            ?.let { raw ->
                boundedTrimmedTruncate(
                    raw, MAX_ANNOUNCEMENT_BODY_LENGTH
                )
            }
            ?.takeIf { v -> v.isNotEmpty() }
    }

/**
 * Round 53 Area A (F1): alias selection AFTER the
 * display clean. firstNonBlankString judged the
 * RAW alias, so a controls-only primary
 * ("title": "\u202E") was non-blank, won, and only
 * then stripped to empty — shadowing a real
 * "heading" beside it (same for body/message and
 * buttonText/button_label, where the button fell
 * back to the generic "Join" instead of the real
 * label). Each alias is now bounded, stripped
 * and (for one-line labels) single-lined FIRST;
 * the first alias still non-empty after its
 * clean wins. A legit alias is byte-identical
 * to the old select-then-clean result.
 * Round 54 Area A (F1): the strip now removes
 * Cn generally (see isInvisibleFormatCodePoint),
 * so a Cn-only alias cleans to empty here too
 * instead of shadowing its real alias.
 */
internal fun firstCleanSingleLineString(
    vararg values: Any?
): String? =
    values.firstNotNullOfOrNull {
        (it as? String)
            ?.let { raw ->
                boundedTrimmedTruncate(
                    raw, MAX_ANNOUNCEMENT_BODY_LENGTH
                )
            }
            ?.let { bounded ->
                singleLineDisplayText(
                    stripUrlFormatControls(bounded)
                )
            }
            ?.takeIf { v -> v.isNotEmpty() }
    }

/** Multiline twin of [firstCleanSingleLineString]:
 * body text keeps its legit newlines, so only
 * the format strip (and the end trim it can
 * expose) runs before the non-empty judge. */
internal fun firstCleanMultilineString(
    vararg values: Any?
): String? =
    values.firstNotNullOfOrNull {
        (it as? String)
            ?.let { raw ->
                boundedTrimmedTruncate(
                    raw, MAX_ANNOUNCEMENT_BODY_LENGTH
                )
            }
            ?.let { bounded ->
                stripUrlFormatControls(bounded).trim()
            }
            ?.takeIf { v -> v.isNotEmpty() }
    }

/**
 * Round 43 Area C: trim-then-truncate without the
 * mega trim copy. Ends-only scan finds the trimmed
 * span; within [maxLength] it returns whole, past
 * it only the bounded head materialises (exactly
 * trim().truncateSurrogateSafe(maxLength)).
 */
internal fun boundedTrimmedTruncate(
    raw: String,
    maxLength: Int
): String {
    if (maxLength <= 0) return ""
    var first = 0
    while (first < raw.length &&
        raw[first].isWhitespace()
    ) {
        first++
    }
    if (first >= raw.length) return ""
    var last = raw.length - 1
    while (last > first && raw[last].isWhitespace()) {
        last--
    }
    return if (last - first + 1 <= maxLength) {
        raw.substring(first, last + 1)
    } else {
        raw.substring(first, first + maxLength)
            .truncateSurrogateSafe(maxLength)
    }
}

/** Bounded trimmed span or null past [maxLength]. */
internal fun boundedTrimmedSpanOrNull(
    raw: String?,
    maxLength: Int
): String? = raw?.let {
    com.example.data.BackupCodec.boundedTrimmedSpan(
        it, maxLength
    )
}?.takeIf { it.isNotEmpty() }

/**
 * Round 40 Area C (NEW6): the first alias that is a
 * STORABLE announcement id. The first-non-blank
 * chains let an invalid primary ("announcementId":
 * "a/b") shadow a valid alias ("id": "valid_1") —
 * the retract was lost, the FCM parse rejected
 * whole, and the launch tap minted nothing, each
 * judged only after the invalid id had won.
 */
internal fun firstStorableAnnouncementId(
    vararg values: Any?
): String? =
    // Cluster B fix: judge the id VERBATIM,
    // never trimmed — isStorableAnnouncementId
    // rejects a padded " abc " (Round 39 F3:
    // invalid-form ids rejected at every
    // entry, parser included), but trimming
    // here rescued it to "abc" on the FCM
    // retract / parse / launch paths alone,
    // so a retract acted on an id form every
    // other entry refuses. A blank alias is
    // not storable and still falls through
    // to the next alias.
    values.firstNotNullOfOrNull {
        (it as? String)?.takeIf { v ->
            OrderedIdListStore.isStorableAnnouncementId(v)
        }
    }

/**
 * Round 41 Area C (NEW7): the first RECOGNISED
 * button-action alias. firstNonBlankString let a
 * bogus primary ("action": "bogus") shadow a real
 * alias ("buttonAction": "link") — fromString read
 * NONE and the button vanished whole. An explicit
 * "none" IS recognised and wins (the owner turned
 * the button off; a stale link alias beside it
 * must not resurrect it). No recognised alias
 * reads absent, so the url inference below stands
 * exactly as for a blank action.
 */
internal fun firstRecognisedButtonAction(
    vararg values: Any?
): String? =
    values.firstNotNullOfOrNull {
        normaliseButtonActionAlias(it as? String)
            ?.takeIf { v ->
                v in RECOGNISED_BUTTON_ACTION_ALIASES
            }
    }

/**
 * Round 16 Area C (P3-5): the first alias that is a VALID
 * announcement URL — a blank or invalid primary (http,
 * userinfo, no host) no longer shadows a good alias.
 */
internal fun firstValidAnnouncementUrl(vararg values: Any?): String? =
    values.firstNotNullOfOrNull {
        boundedTrimmedSpanOrNull(
            it as? String, MAX_ANNOUNCEMENT_URL_LENGTH
        )?.takeIf { v -> isValidHttpUrlWithHost(v) }
    }

/**
 * Round 16 Area C (P3-14): tray identity is the TAG, not a
 * 32-bit hash. Two ids colliding in hashCode()+4000 used to
 * overwrite/cancel each other's tray copy. The tag carries
 * the full id; the numeric id is a constant. The legacy
 * formula stays for cancelling tray copies an older build
 * posted.
 */
internal const val ANNOUNCEMENT_TRAY_NOTIFICATION_ID = 4000

internal fun announcementTrayTag(announcementId: String): String =
    if (announcementId.length <= 512) {
        "announcement:$announcementId"
    } else {
        val digest = java.security.MessageDigest
            .getInstance("SHA-256")
            .digest(announcementId.toByteArray(Charsets.UTF_8))
        "announcement:h" +
            digest.joinToString("") { "%02x".format(it) }
    }

internal fun legacyAnnouncementTrayNotificationId(announcementId: String): Int =
    announcementId.hashCode() + 4000

/**
 * Round 31 Area C (P4): tray ids owned by other
 * surfaces — foreground service 1001, reminders
 * 2001/2002, the tagged announcement id 4000, update
 * 7001. A legacy hash id (hashCode()+4000) can land
 * exactly on one of these; cancelling it untagged
 * would kill that surface's tray item (e.g. the
 * update install item) instead of the announcement's
 * legacy copy. The legacy cancel is skipped for a
 * reserved id — the tagged cancel still retracts
 * every copy this build posted, and a pre-tag legacy
 * copy whose hash collides with a reserved id is the
 * documented residual (it is indistinguishable from
 * the reserved item anyway).
 */
internal val RESERVED_TRAY_NOTIFICATION_IDS =
    setOf(1001, 2001, 2002, ANNOUNCEMENT_TRAY_NOTIFICATION_ID, 7001)

internal fun legacyTrayCancelId(announcementId: String): Int? =
    legacyAnnouncementTrayNotificationId(announcementId)
        .takeIf { it !in RESERVED_TRAY_NOTIFICATION_IDS }

/**
 * Round 16 Area C (P3-14): PendingIntent identity widened
 * past the 32-bit request code. Intent.filterEquals ignores
 * extras, so two announcements whose id hashes collided
 * shared ONE launch/alarm PendingIntent (the second tap/
 * alarm carried the first's extras). The data URI — part of
 * filterEquals — now carries the full encoded id, so a
 * request-code collision is harmless. The scheme is neither
 * the invite-link scheme nor a verification link, so
 * MainActivity's data handlers ignore it.
 */
internal fun announcementPendingIntentData(kind: String, seed: String): String {
    // Round 42 Area C (F25): a mega title/body seed
    // hashes to a bounded identity, never a mega
    // data URI.
    val boundedSeed = if (seed.length <= 512) seed else {
        val digest = java.security.MessageDigest
            .getInstance("SHA-256")
            .digest(seed.toByteArray(Charsets.UTF_8))
        "h" + digest.joinToString("") { "%02x".format(it) }
    }
    val encoded = java.net.URLEncoder.encode(boundedSeed, "UTF-8")
        .replace("+", "%20")
    return "onecrore-announcement://$kind/$encoded"
}

/**
 * Round 13 Area C (P3-11): versioned guard/tombstone entries
 * are "id:version", but an id may itself contain ':' (cloud
 * doc ids are not restricted here). Splitting on the FIRST
 * colon read id "a:b" as "a" — its guard/tombstone never
 * matched, so a deleted/dispatched announcement flowed
 * again. Parse from the LAST colon, and only when the tail
 * is a plain non-negative number; otherwise the whole entry
 * is a bare id (permanent tombstone / version-less guard).
 * Returns id to version (null = bare).
 *
 * Round 14 Area C (P3-4): that encoding is still ambiguous —
 * a BARE id ending in ":digits" ("a:123", a permanent
 * tombstone / version-less guard) parsed as id "a" at
 * version 123, so the real "a:123" was never blocked and a
 * different announcement "a" was. New writes ESCAPE the id
 * (\\ and \:) via encodeVersionedIdEntry, so a bare
 * "a:123" stores as "a\\:123" and a versioned one as
 * "a\\:123:456" — the separator is the last UNESCAPED colon.
 * Legacy unescaped entries parse exactly as before (last
 * colon), so existing guards/tombstones keep matching.
 */
internal fun escapeVersionedId(id: String): String =
    id.replace("\\", "\\\\").replace(":", "\\:")

internal fun unescapeVersionedId(raw: String): String {
    if ('\\' !in raw) return raw
    val out = StringBuilder(raw.length)
    var i = 0
    while (i < raw.length) {
        if (raw[i] == '\\' && i + 1 < raw.length &&
            (raw[i + 1] == '\\' || raw[i + 1] == ':')
        ) {
            out.append(raw[i + 1])
            i += 2
        } else {
            out.append(raw[i])
            i++
        }
    }
    return out.toString()
}

/** Structured write form: escaped id, plus ":version" when
 * [version] is non-null (0 is a real versioned entry).
 * Round 41 Area C (NEW6): the version clamps to the
 * parser's timestamp bound — a version past 2100 is
 * corrupt, and writing it whole minted an entry the
 * bounded read below would drop (resurrect/repost). */
internal fun encodeVersionedIdEntry(id: String, version: Long?): String =
    // Round 42 Area C (F13): an out-of-range version
    // is corrupt, not year-2100 truth — clamping
    // pinned it permanent-newest. It encodes bare
    // (permanent tombstone / version-less guard),
    // never a fabricated future version.
    if (version == null ||
        version !in 0L..AnnouncementParser.MAX_TIMESTAMP_MILLIS
    ) {
        escapeVersionedId(id)
    } else {
        "${escapeVersionedId(id)}:$version"
    }

internal fun parseVersionedIdEntry(entry: String): Pair<String, Long?> {
    // Last UNESCAPED colon separates the version; escaped
    // colons belong to the id. Legacy entries carry no
    // escapes, so this is their last colon, as before.
    var idx = -1
    var i = 0
    while (i < entry.length) {
        when {
            entry[i] == '\\' && i + 1 < entry.length &&
                (entry[i + 1] == '\\' || entry[i + 1] == ':') -> i += 2
            entry[i] == ':' -> { idx = i; i++ }
            else -> i++
        }
    }
    if (idx <= 0 || idx == entry.lastIndex) {
        return unescapeVersionedId(entry) to null
    }
    val tail = entry.substring(idx + 1)
    if (tail.isEmpty() || !tail.all { it.isDigit() }) {
        return unescapeVersionedId(entry) to null
    }
    val version = tail.toLongOrNull()
        ?: return unescapeVersionedId(entry) to null
    return unescapeVersionedId(entry.substring(0, idx)) to version
}

/**
 * Round 41 Area C (NEW6): is a stored tombstone /
 * dispatched-guard entry one this build could have
 * written? The cap-200 reads judged blank/length
 * only, so a corrupt entry ("a/b:<huge version>")
 * held a cap slot, sorted newest in the dispatched
 * prune, evicted a REAL tombstone/guard, and the
 * next write persisted the corrupt entry while the
 * evicted announcement resurrected/re-posted. The
 * id must be storable and a digit version tail
 * must parse inside the parser's timestamp bound
 * (0..2100) — an overflowing tail is corrupt, not
 * a bare id (parseVersionedIdEntry reads it bare).
 * Bare entries (permanent tombstone / version-less
 * guard, escaped colon included) judge by id alone.
 */
internal fun isValidVersionedAnnouncementEntry(
    entry: String
): Boolean = canonicalVersionedAnnouncementEntry(entry) != null

/**
 * Round 42 Area C (F13): ONE canonical form per
 * tombstone/dispatched entry, judged before cap
 * and dedupe in both stores. Legacy leading-zero
 * versions (id:00123) canonicalise to id:123 so
 * they share one cap slot/budget; non-canonical
 * numeric-ish tails (id:+123, "id: 123", :123,
 * bare "id:", negative/overflow/future tails)
 * are corrupt and rejected whole — they used to
 * fall back to bare ids, pinning permanent or
 * splitting budgets. An escaped colon still
 * belongs to the id (a\:123 is a bare id).
 */
internal fun canonicalVersionedAnnouncementEntry(
    entry: String
): String? {
    if (entry.isEmpty() ||
        entry.length > OrderedIdListStore.MAX_ID_CHARS
    ) return null
    var idx = -1
    var i = 0
    while (i < entry.length) {
        when {
            entry[i] == '\\' && i + 1 < entry.length &&
                (entry[i + 1] == '\\' ||
                    entry[i + 1] == ':') -> i += 2
            entry[i] == ':' -> { idx = i; i++ }
            else -> i++
        }
    }
    if (idx == 0) return null
    if (idx > 0) {
        val tail = entry.substring(idx + 1)
        val idPart = unescapeVersionedId(
            entry.substring(0, idx)
        )
        if (tail.isEmpty()) return null
        if (tail.all { it.isDigit() }) {
            val version = tail.toLongOrNull()
                ?: return null
            if (version !in
                0L..AnnouncementParser.MAX_TIMESTAMP_MILLIS
            ) return null
            if (!OrderedIdListStore
                    .isStorableAnnouncementId(idPart)
            ) return null
            return encodeVersionedIdEntry(idPart, version)
        }
        // Numeric-ish but non-canonical tail: signed,
        // padded, decimal or exponent forms are
        // corrupt version attempts, not bare ids.
        val trimmed = tail.trim()
        if (trimmed.isNotEmpty() &&
            trimmed.all {
                it.isDigit() || it == '+' || it == '-' ||
                    it == '.' || it == 'e' || it == 'E'
            } && trimmed.any { it.isDigit() }
        ) return null
        // A genuine colon-bearing bare id.
        return entry.takeIf {
            OrderedIdListStore.isStorableAnnouncementId(
                unescapeVersionedId(it)
            )
        }?.let {
            escapeVersionedId(unescapeVersionedId(it))
        }
    }
    return entry.takeIf {
        OrderedIdListStore.isStorableAnnouncementId(
            unescapeVersionedId(it)
        )
    }?.let { escapeVersionedId(unescapeVersionedId(it)) }
}

data class AnnouncementItem(
    val id: String,
    val title: String,
    val body: String,
    val imageUrl: String? = null,
    val buttonText: String? = null,
    val buttonAction: AnnouncementAction = AnnouncementAction.NONE,
    val buttonUrl: String? = null,
    val startAtMillis: Long = 0L,
    val endAtMillis: Long = Long.MAX_VALUE,
    val maxShowsPerDay: Int = DEFAULT_MAX_SHOWS_PER_DAY,
    val maxShowsPerWeek: Int = DEFAULT_MAX_SHOWS_PER_WEEK,
    val priority: Int = 0,
    val scheduledAtMillis: Long = 0L,
    val targetAudience: AnnouncementAudience = AnnouncementAudience.ALL,
    val inactiveDaysThreshold: Int = DEFAULT_INACTIVE_DAYS_THRESHOLD,
    val isUrgent: Boolean = false,
    // Fix 297 (owner order 4 Dec 2026: "sirf ek martaba" option):
    // when true, the announcement shows only on its start day and
    // only once — after one show, or after the start day passes, it
    // never shows again (next day included). Default false keeps
    // every existing announcement exactly as today.
    val showOnce: Boolean = false,
    // Fix R5-S-P3-3 (Round 5): the owner can pause a live announcement
    // without deleting it. The parser sets this from the doc's active
    // flag; toFirestoreMap writes it; the dialog exposes it on edit.
    val active: Boolean = true,
    // Fix 109 (29 Nov 2026, owner order: a correction must reach
    // EVERYONE): the cloud doc's updatedAt (server time, stamped by
    // toFirestoreMap on every write). The parser reads it; the
    // eligibility checks compare it with the version the user has
    // already seen (StoredRecord.lastSeenVersionMillis) — an edit is a
    // NEW version, so actedOn and the daily/weekly caps stop suppressing
    // it until the new version has been shown once. 0 = no version
    // stamped (docs written before fix 105) → old behaviour.
    // Fix 118 (Round 6 S6-P3-1): which owner authored this announcement,
    // so a departing owner can be identified for cleanup. Stamped by the
    // publish path from the signed-in owner's email; empty for docs
    // written before this fix (the other owner can still delete those).
    val authorEmail: String = "",
    val updatedAtMillis: Long = 0L,
    val cloudPublished: Boolean = true,
    // Fix R4-A-P2-1 (Round 4): local-only flag — this item is an EDIT of an
    // announcement that may already have been pushed. The publish/retry
    // paths read the cloud marker when this is true and clear it so the
    // correction re-pushes once. NOT a cloud field (never in toFirestoreMap).
    val needsRepush: Boolean = false,
    // Round 8 Area C (P2): local-only owner of this item's PENDING
    // work (!cloudPublished / needsRepush). Round 7 stamped ONE
    // pending owner for the whole store, so after A signed out with
    // pending work and B signed in and created pending work of
    // their own, B's work was blocked for B and dispatchable /
    // publishable under A. The owner now travels with the item;
    // blank = legacy unstamped (the store-level pending-owner
    // stamp is the fallback). NOT a cloud field.
    val pendingOwnerUserId: String = ""
) {
    /** Still owes the cloud a write (unpublished or re-push owed). */
    val isPendingWork: Boolean
        get() = !cloudPublished || needsRepush
    /** A button is stored (text + action + link for LINK),
     * openable or not — a preserved pre-policy http link
     * (P3-1) is stored data the write path must not delete. */
    val hasStoredButton: Boolean
        get() = !buttonText.isNullOrBlank() &&
            buttonAction != AnnouncementAction.NONE &&
            (buttonAction != AnnouncementAction.LINK || !buttonUrl.isNullOrBlank())

    /** Round 18 Area C (P3-1): only an OPENABLE button is
     * shown/tappable. A LINK button whose URL fails strict
     * https (preserved http) used to render, and its tap
     * marked the announcement ACTED while opening nothing. */
    val hasActionButton: Boolean
        get() = hasStoredButton &&
            (buttonAction != AnnouncementAction.LINK ||
                isValidHttpUrlWithHost(buttonUrl.orEmpty()))

    val effectiveStartAtMillis: Long
        get() = maxOf(startAtMillis, scheduledAtMillis)

    fun isScheduledForFuture(nowMillis: Long): Boolean {
        return effectiveStartAtMillis > nowMillis
    }

    // Fix 119 (Round 7 A-P2-4): the retry loop must not re-stamp
    // updatedAt — a re-write of an already-landed write would mint a
    // spurious "new version" and the poller + popup would re-push /
    // re-show identical content. The publish path stamps every genuine
    // create/edit (default true); the retry passes false when the doc
    // already exists server-side.
    fun toFirestoreMap(nowMillis: Long = System.currentTimeMillis(), stampUpdatedAt: Boolean = true): Map<String, Any?> {
        // Round 42 Area C (F23/F24): write path bounds
        // like the parser — a directly-constructed
        // mega/negative/unknown item never persists
        // whole for other phones. UNKNOWN audience
        // writes inactive (fail closed everywhere),
        // a negative end expires at the start, and
        // extreme nowMillis clamps into range.
        val safeNow = nowMillis.coerceIn(
            AnnouncementParser.MIN_TIMESTAMP_MILLIS,
            AnnouncementParser.MAX_TIMESTAMP_MILLIS
        )
        val effectiveStart = (effectiveStartAtMillis.takeIf { it > 0L } ?: safeNow)
            .coerceIn(
                AnnouncementParser.MIN_TIMESTAMP_MILLIS,
                AnnouncementParser.MAX_TIMESTAMP_MILLIS
            )
        // Round 13 Area C (P3-5): saturating add — an extreme
        // start (near Long.MAX_VALUE) overflowed start + 7d
        // into a negative end, and Timestamp(Date(negative))
        // wrote a pre-1970 window. Clamp at the parser's max.
        val effectiveEnd = if (endAtMillis == Long.MAX_VALUE) {
            val plusWeek = effectiveStart + 7L * ONE_DAY_MILLIS
            if (plusWeek < effectiveStart) {
                AnnouncementParser.MAX_TIMESTAMP_MILLIS
            } else {
                minOf(plusWeek, AnnouncementParser.MAX_TIMESTAMP_MILLIS)
            }
        } else if (endAtMillis <= 0L) {
            effectiveStart
        } else {
            endAtMillis.coerceIn(
                AnnouncementParser.MIN_TIMESTAMP_MILLIS,
                AnnouncementParser.MAX_TIMESTAMP_MILLIS
            )
        }
        val map = mutableMapOf<String, Any?>(
            "id" to id,
            // Fix R5-S-P3-3 (Round 5): write the item's own active flag —
            // hardcoding true here made pausing impossible.
            "active" to (active &&
                targetAudience != AnnouncementAudience.UNKNOWN),
            // Fix R5-A-P3-1/S-P3-2 (Round 5): stamp every write with the
            // server time. The poller records this as the version it sent
            // (pushSentVersion), and the app's marker clear compares it —
            // so a marker for an older version is cleared (re-push) while
            // a marker for the current version is left alone (no duplicate).
            // Round 43 Area C: bound before trim
            // copy on the write path (both maps).
            "title" to boundedTrimmedTruncate(
                title, MAX_ANNOUNCEMENT_TITLE_LENGTH
            ),
            "body" to boundedTrimmedTruncate(
                body, MAX_ANNOUNCEMENT_BODY_LENGTH
            ),
            "startAt" to com.google.firebase.Timestamp(Date(effectiveStart)),
            "startAtMillis" to effectiveStart,
            "endAt" to com.google.firebase.Timestamp(Date(effectiveEnd)),
            "endAtMillis" to effectiveEnd,
            // Round 14 Area C (P3-3): bounded on write too — a
            // directly-constructed item never persists an
            // out-of-range cap/priority for other phones.
            "maxShowsPerDay" to maxShowsPerDay.coerceIn(
                1, MAX_SHOWS_PER_DAY_LIMIT
            ),
            "maxShowsPerWeek" to maxShowsPerWeek.coerceIn(
                1, MAX_SHOWS_PER_WEEK_LIMIT
            ),
            "priority" to priority.coerceIn(MIN_PRIORITY, MAX_PRIORITY),
            "targetAudience" to targetAudience.wireValue,
            "inactiveDays" to inactiveDaysThreshold.coerceIn(
                1, MAX_INACTIVE_DAYS_THRESHOLD
            ),
            "isUrgent" to isUrgent,
            // Fix 297: persist the "sirf ek martaba" option.
            "showOnce" to showOnce
        )
        // Fix 119 (Round 7 A-P2-4): stamp only when asked — a retry
        // re-write of an already-landed doc must keep the landed version.
        if (stampUpdatedAt) {
            map["updatedAt"] = com.google.firebase.firestore.FieldValue.serverTimestamp()
        }
        // Fix 118 (Round 6 S6-P3-1): stamp the author so a departing
        // owner's announcements can be found for cleanup.
        val cleanAuthorEmail = boundedTrimmedTruncate(
            authorEmail, 254
        )
        if (cleanAuthorEmail.isNotEmpty()) {
            map["authorEmail"] = cleanAuthorEmail
        } else {
            // Round 17 Area C (P2-1): merge writes resurrect stale
            // fields — a cleared author must delete the cloud
            // value, not leave the old one to come back on fetch.
            map["authorEmail"] =
                com.google.firebase.firestore.FieldValue.delete()
        }
        if (scheduledAtMillis > 0L) {
            val cleanScheduledAt = scheduledAtMillis
                .coerceAtMost(AnnouncementParser.MAX_TIMESTAMP_MILLIS)
            map["scheduledAt"] = com.google.firebase.Timestamp(Date(cleanScheduledAt))
            map["scheduledAtMillis"] = cleanScheduledAt
            map["dispatched"] = scheduledAtMillis <= safeNow
        } else {
            // Round 17 Area C (P2-1): unscheduling must clear the
            // cloud schedule stamps too (see authorEmail above).
            map["scheduledAt"] =
                com.google.firebase.firestore.FieldValue.delete()
            map["scheduledAtMillis"] =
                com.google.firebase.firestore.FieldValue.delete()
            map["dispatched"] = true
        }
        val cleanImageUrl = boundedTrimmedSpanOrNull(
            imageUrl, MAX_ANNOUNCEMENT_URL_LENGTH
        )
        if (cleanImageUrl != null &&
            (isValidHttpUrlWithHost(cleanImageUrl) ||
                isPreservableHttpUrl(cleanImageUrl))
        ) {
            map["imageUrl"] = cleanImageUrl
        } else {
            // Fix R2-A-P3-2: a merge write must clear a removed image, or
            // an edit that drops the banner keeps showing the old one.
            map["imageUrl"] = com.google.firebase.firestore.FieldValue.delete()
        }
        if (hasStoredButton) {
            map["buttonText"] = buttonText?.let {
                boundedTrimmedTruncate(
                    it, MAX_ANNOUNCEMENT_BUTTON_LENGTH
                )
            }
            map["buttonAction"] = buttonAction.wireValue
            val cleanButtonUrl = boundedTrimmedSpanOrNull(
                buttonUrl, MAX_ANNOUNCEMENT_URL_LENGTH
            )
            if (cleanButtonUrl != null &&
                (isValidHttpUrlWithHost(cleanButtonUrl) ||
                    isPreservableHttpUrl(cleanButtonUrl))
            ) {
                map["buttonUrl"] = cleanButtonUrl
            } else {
                // Round 17 Area C (P2-1): a button kept but its
                // link cleared — delete the stale cloud link
                // (top-level and nested; a merge write merges
                // the nested map, so omitting "url" kept it).
                map["buttonUrl"] =
                    com.google.firebase.firestore.FieldValue.delete()
            }
            map["button"] = buildMap<String, Any?> {
                put(
                    "text",
                    buttonText?.let {
                        boundedTrimmedTruncate(
                            it,
                            MAX_ANNOUNCEMENT_BUTTON_LENGTH
                        )
                    }
                )
                put("action", buttonAction.wireValue)
                // Round 18 Area C (P2-2): nested alias fields
                // resurrect on a merge write exactly like the
                // top-level ones below.
                put(
                    "label",
                    com.google.firebase.firestore.FieldValue.delete()
                )
                put(
                    "type",
                    com.google.firebase.firestore.FieldValue.delete()
                )
                put(
                    "link",
                    com.google.firebase.firestore.FieldValue.delete()
                )
                if (cleanButtonUrl != null &&
                    (isValidHttpUrlWithHost(cleanButtonUrl) ||
                        isPreservableHttpUrl(cleanButtonUrl))
                ) {
                    put("url", cleanButtonUrl)
                } else {
                    put(
                        "url",
                        com.google.firebase.firestore.FieldValue.delete()
                    )
                }
            }
        } else {
            // Fix R2-A-P3-2: same for a removed action button.
            map["buttonText"] = com.google.firebase.firestore.FieldValue.delete()
            map["buttonAction"] = com.google.firebase.firestore.FieldValue.delete()
            map["buttonUrl"] = com.google.firebase.firestore.FieldValue.delete()
            map["button"] = com.google.firebase.firestore.FieldValue.delete()
        }
        // Round 18 Area C (P2-2): delete EVERY parser alias on
        // a merge write. Only canonical fields were written /
        // deleted before, so a legacy alias beside them
        // (image_url, button_text + action + linkUrl,
        // scheduled_at / sendAt, audience / targeting, ...)
        // survived the write and resurrected on the next
        // fetch — a cleared image/button/schedule came back,
        // and a targeted audience alias beat an explicit
        // targetAudience=all (the parser's targeted-wins
        // rule), so clearing the audience never worked.
        // Canonical values above are always written, so no
        // alias carries data this write does not. The one
        // exception is updated_at on a no-stamp retry write:
        // it may be the doc's only version stamp, and the
        // canonical updatedAt beside it already wins.
        val aliasFields = mutableListOf(
            "heading", "message", "description",
            "image_url", "pictureUrl", "picture_url",
            "bannerUrl", "banner_url", "image",
            "button_text", "button_action", "action",
            "button_url", "linkUrl", "url", "link",
            "scheduled_at", "sendAt", "send_at",
            "start_at", "end_at",
            "max_shows_per_day", "max_shows_per_week",
            "target_audience", "audience", "targeting",
            "targetType", "target_type",
            "inactive_days", "inactiveDaysThreshold",
            "inactive_days_threshold",
            "urgent", "is_urgent", "show_once",
            "isActive", "enabled",
            // Round 42 Area C (F17): every alias the
            // parser now reads deletes on merge too.
            "headline", "name", "subject", "text",
            "content", "details", "imageURL", "banner",
            "coverUrl", "cover_url", "thumbnailUrl",
            "thumbnail_url", "photoUrl", "photo_url",
            "buttonLabel", "button_label", "ctaText",
            "cta_text", "label", "cta", "ctaUrl",
            "cta_url", "button_link", "href",
            "scheduleAt", "scheduled_at_millis",
            "sendAtMillis", "publishAt", "publish_at",
            "startsAt", "starts_at", "start_at_millis",
            "beginAt", "endsAt", "ends_at",
            "end_at_millis", "expireAt", "expiresAt",
            "expires_at", "author", "author_email",
            "createdBy", "created_by", "ownerEmail",
            "is_deleted", "isDeleted", "status",
            "state", "dailyCap", "weeklyCap",
            "maxPerDay", "maxPerWeek", "once",
            "modifiedAt", "lastModified",
            "updated_at_millis",
            // Round 58 Area C (F4): every
            // cap alias the parser reads
            // deletes on merge too — kebab
            // twins, perDayCap/dayCap kin,
            // inactive-days, is-urgent and
            // show-once forms included.
            "dailyLimit", "maxDailyShows",
            "showsPerDay", "daily_cap",
            "max_per_day", "daily_limit",
            "max_daily_shows", "shows_per_day",
            "weeklyLimit", "maxWeeklyShows",
            "showsPerWeek", "weekly_cap",
            "max_per_week", "weekly_limit",
            "max_weekly_shows", "shows_per_week",
            "max-shows-per-day", "daily-cap",
            "max-per-day", "daily-limit",
            "max-daily-shows", "shows-per-day",
            "max-shows-per-week", "weekly-cap",
            "max-per-week", "weekly-limit",
            "max-weekly-shows", "shows-per-week",
            "perDayCap", "dayCap", "perWeekCap",
            "weekCap", "maxShowsDaily",
            "maxShowsWeekly", "inactive-days",
            "inactive-days-threshold",
            "is-urgent", "show-once",
            "show-once-only", "showOnceOnly",
            // Round 59 Area C (F4): every
            // new cap / once alias deletes
            // on merge too.
            "dailyMax", "maxDaily", "perDayLimit",
            "limitPerDay", "dayLimit", "showsDaily",
            "daily_max", "max_daily", "per_day_limit",
            "limit_per_day", "day_limit", "shows_daily",
            "daily-max", "max-daily", "per-day-limit",
            "limit-per-day", "day-limit", "shows-daily",
            "weeklyMax", "maxWeekly", "perWeekLimit",
            "limitPerWeek", "weekLimit", "showsWeekly",
            "weekly_max", "max_weekly", "per_week_limit",
            "limit_per_week", "week_limit", "shows_weekly",
            "weekly-max", "max-weekly", "per-week-limit",
            "limit-per-week", "week-limit", "shows-weekly",
            "once_only", "once-only", "singleShow",
            "single_show", "single-show", "oneTimeShow",
            "one_time_show", "one-time-show",
            // Round 60 Area C (F4): every
            // new cap / once / urgent /
            // targeting alias deletes on
            // merge too.
            "dailyAllowance", "maxPer24h", "per24hLimit",
            "impressionsPerDay", "viewsPerDay", "frequencyCapDaily",
            "daily_allowance", "max_per_24h", "per_24h_limit",
            "impressions_per_day", "views_per_day", "frequency_cap_daily",
            "daily-allowance", "max-per-24h", "per-24h-limit",
            "impressions-per-day", "views-per-day", "frequency-cap-daily",
            "weeklyAllowance", "maxPer7d", "per7dLimit",
            "impressionsPerWeek", "viewsPerWeek", "frequencyCapWeekly",
            "weekly_allowance", "max_per_7d", "per_7d_limit",
            "impressions_per_week", "views_per_week", "frequency_cap_weekly",
            "weekly-allowance", "max-per-7d", "per-7d-limit",
            "impressions-per-week", "views-per-week", "frequency-cap-weekly",
            "singleUse", "oneShot", "displayOnce",
            "oncePerUser", "show_one_time", "single_use",
            "one_shot", "display_once", "once_per_user",
            "showOneTime", "single-use", "one-shot",
            "display-once", "once-per-user", "show-one-time",
            "critical", "important", "high_priority",
            "highPriority", "high-priority", "inactiveForDays",
            "daysInactive", "inactivityDays", "lastSeenDays",
            "days_since_active", "inactive_for_days", "days_inactive",
            "inactivity_days", "last_seen_days", "daysSinceActive",
            "inactive-for-days", "days-inactive", "inactivity-days",
            "last-seen-days", "days-since-active",
            // Round 61 Area C (F4): every
            // new cap / once / urgent /
            // targeting alias deletes on
            // merge too.
            "dailyQuota", "quotaPerDay", "capPerDay",
            "displaysPerDay", "impressionsDaily", "viewsDaily",
            "daily_quota", "quota_per_day", "cap_per_day",
            "displays_per_day", "impressions_daily", "views_daily",
            "daily-quota", "quota-per-day", "cap-per-day",
            "displays-per-day", "impressions-daily", "views-daily",
            "weeklyQuota", "quotaPerWeek", "capPerWeek",
            "displaysPerWeek", "impressionsWeekly", "viewsWeekly",
            "weekly_quota", "quota_per_week", "cap_per_week",
            "displays_per_week", "impressions_weekly", "views_weekly",
            "weekly-quota", "quota-per-week", "cap-per-week",
            "displays-per-week", "impressions-weekly", "views-weekly",
            "onceOnly", "onlyOnce", "oneTimeOnly",
            "singleDisplay", "once_only", "only_once",
            "one_time_only", "single_display", "once-only",
            "only-once", "one-time-only", "single-display",
            "isCritical", "priorityHigh", "topPriority",
            "is_critical", "priority_high", "top_priority",
            "is-critical", "priority-high", "top-priority",
            "inactiveThreshold", "daysSinceLastSeen", "idleDays",
            "daysIdle", "absentDays", "inactive_threshold",
            "days_since_last_seen", "idle_days", "days_idle",
            "absent_days", "inactive-threshold", "days-since-last-seen",
            "idle-days", "days-idle", "absent-days",
            // Round 62 Area C (F4): every
            // new cap / once / urgent /
            // targeting alias deletes on
            // merge too.
            "displaysDaily", "frequencyDaily", "dailyFrequency",
            "displays_daily", "frequency_daily", "daily_frequency",
            "displays-daily", "frequency-daily", "daily-frequency",
            "displaysWeekly", "frequencyWeekly", "weeklyFrequency",
            "displays_weekly", "frequency_weekly", "weekly_frequency",
            "displays-weekly", "frequency-weekly", "weekly-frequency",
            "displayOnceOnly", "oneDisplay", "onlyOneDisplay",
            "onceEver", "display_once_only", "one_display",
            "only_one_display", "once_ever", "display-once-only",
            "one-display", "only-one-display", "once-ever",
            "urgentFlag", "priorityUrgent", "highestPriority",
            "maxPriority", "criticalPriority", "isEmergency",
            "urgent_flag", "priority_urgent", "highest_priority",
            "max_priority", "critical_priority", "is_emergency",
            "urgent-flag", "priority-urgent", "highest-priority",
            "max-priority", "critical-priority", "is-emergency",
            "inactiveAfterDays", "daysSinceVisit", "lastActiveDays",
            "daysAway", "awayDays", "dormantDays",
            "daysDormant", "inactivityThreshold", "idleThreshold",
            "absentThreshold", "inactive_after_days", "days_since_visit",
            "last_active_days", "days_away", "away_days",
            "dormant_days", "days_dormant", "inactivity_threshold",
            "idle_threshold", "absent_threshold", "inactive-after-days",
            "days-since-visit", "last-active-days", "days-away",
            "away-days", "dormant-days", "days-dormant",
            "inactivity-threshold", "idle-threshold", "absent-threshold",
            // Round 63 Area C (F4): every
            // new cap / once / urgent /
            // targeting alias likewise.
            "dailyImpressions", "daily_impressions", "daily-impressions",
            "dailyViews", "daily_views", "daily-views",
            "dailyShows", "daily_shows", "daily-shows",
            "limitDaily", "limit_daily", "limit-daily",
            "capDaily", "cap_daily", "cap-daily",
            "weeklyImpressions", "weekly_impressions", "weekly-impressions",
            "weeklyViews", "weekly_views", "weekly-views",
            "weeklyShows", "weekly_shows", "weekly-shows",
            "limitWeekly", "limit_weekly", "limit-weekly",
            "capWeekly", "cap_weekly", "cap-weekly",
            "showOnlyOnce", "show_only_once", "show-only-once",
            "oneShow", "one_show", "one-show",
            "onlyOneShow", "only_one_show", "only-one-show",
            "displayOneTime", "display_one_time", "display-one-time",
            "oneTimeDisplay", "one_time_display", "one-time-display",
            "urgentPriority", "urgent_priority", "urgent-priority",
            "priorityCritical", "priority_critical", "priority-critical",
            "emergencyFlag", "emergency_flag", "emergency-flag",
            "criticalFlag", "critical_flag", "critical-flag",
            "daysAbsent", "days_absent", "days-absent",
            "offlineDays", "offline_days", "offline-days",
            "daysOffline", "days_offline", "days-offline",
            "idleForDays", "idle_for_days", "idle-for-days",
            // Round 64 Area C (F3): every
            // new cap / once / urgent /
            // targeting alias likewise.
            "quotaDaily", "quota_daily", "quota-daily",
            "dailyDisplayLimit", "daily_display_limit", "daily-display-limit",
            "maxImpressionsDaily", "max_impressions_daily", "max-impressions-daily",
            "quotaWeekly", "quota_weekly", "quota-weekly",
            "weeklyDisplayLimit", "weekly_display_limit", "weekly-display-limit",
            "maxImpressionsWeekly", "max_impressions_weekly", "max-impressions-weekly",
            "oneTime", "one_time", "one-time",
            "singleTime", "single_time", "single-time",
            "showSingleTime", "show_single_time", "show-single-time",
            "displaySingle", "display_single", "display-single",
            "emergency", "isImportant", "is_important",
            "is-important", "importantFlag", "important_flag",
            "important-flag", "priorityEmergency", "priority_emergency",
            "priority-emergency", "absentForDays", "absent_for_days",
            "absent-for-days", "offlineForDays", "offline_for_days",
            "offline-for-days", "awayForDays", "away_for_days",
            "away-for-days", "dormantForDays", "dormant_for_days",
            "dormant-for-days", "daysSinceLastActive", "days_since_last_active",
            "days-since-last-active", "daysSinceLastVisit", "days_since_last_visit",
            "days-since-last-visit", "lastVisitDays", "last_visit_days",
            "last-visit-days"
        )
        if (stampUpdatedAt) aliasFields += "updated_at"
        aliasFields.forEach { alias ->
            map[alias] =
                com.google.firebase.firestore.FieldValue.delete()
        }
        return map
    }

    fun toJsonObject(): JSONObject {
        return JSONObject().apply {
            put("id", id)
            put(
                "title", boundedTrimmedTruncate(
                    title, MAX_ANNOUNCEMENT_TITLE_LENGTH
                )
            )
            put(
                "body", boundedTrimmedTruncate(
                    body, MAX_ANNOUNCEMENT_BODY_LENGTH
                )
            )
            val cleanImageUrl = boundedTrimmedSpanOrNull(
                imageUrl, MAX_ANNOUNCEMENT_URL_LENGTH
            )
            if (cleanImageUrl != null &&
                (isValidHttpUrlWithHost(cleanImageUrl) ||
                    isPreservableHttpUrl(cleanImageUrl))
            ) put("imageUrl", cleanImageUrl)
            val cleanButtonText = buttonText?.let {
                boundedTrimmedTruncate(
                    it, MAX_ANNOUNCEMENT_BUTTON_LENGTH
                )
            }?.takeIf { it.isNotEmpty() }
            if (cleanButtonText != null) put(
                "buttonText", cleanButtonText
            )
            put("buttonAction", buttonAction.wireValue)
            val cleanButtonUrl = boundedTrimmedSpanOrNull(
                buttonUrl, MAX_ANNOUNCEMENT_URL_LENGTH
            )
            if (cleanButtonUrl != null &&
                (isValidHttpUrlWithHost(cleanButtonUrl) ||
                    isPreservableHttpUrl(cleanButtonUrl))
            ) put("buttonUrl", cleanButtonUrl)
            put(
                "startAtMillis", startAtMillis.coerceIn(
                    0L, AnnouncementParser.MAX_TIMESTAMP_MILLIS
                )
            )
            put(
                "endAtMillis",
                if (endAtMillis == Long.MAX_VALUE) {
                    Long.MAX_VALUE
                } else {
                    endAtMillis.coerceIn(
                        0L,
                        AnnouncementParser.MAX_TIMESTAMP_MILLIS
                    )
                }
            )
            put(
                "maxShowsPerDay",
                maxShowsPerDay.coerceIn(1, MAX_SHOWS_PER_DAY_LIMIT)
            )
            put(
                "maxShowsPerWeek",
                maxShowsPerWeek.coerceIn(1, MAX_SHOWS_PER_WEEK_LIMIT)
            )
            put("priority", priority.coerceIn(MIN_PRIORITY, MAX_PRIORITY))
            put(
                "scheduledAtMillis", scheduledAtMillis.coerceIn(
                    0L, AnnouncementParser.MAX_TIMESTAMP_MILLIS
                )
            )
            put("targetAudience", targetAudience.wireValue)
            put(
                "inactiveDaysThreshold",
                inactiveDaysThreshold.coerceIn(1, MAX_INACTIVE_DAYS_THRESHOLD)
            )
            put("isUrgent", isUrgent)
            // Fix 297: round-trip the "sirf ek martaba" option.
            put("showOnce", showOnce)
            // Fix 113 (Round 6 P2-1/P2-3): round-trip pause + version, or
            // every stored copy reloads as active with version 0 — a paused
            // announcement keeps popping/pushing, and a Join tap on a stored
            // copy never sticks (the next cloud fetch looks like a new version).
            put(
                "active", active &&
                    targetAudience != AnnouncementAudience.UNKNOWN
            )
            put(
                "updatedAtMillis", updatedAtMillis.coerceIn(
                    0L, AnnouncementParser.MAX_TIMESTAMP_MILLIS
                )
            )
            // Fix 118 (Round 6 S6-P3-1): round-trip the author.
            val cleanAuthorEmail = boundedTrimmedTruncate(
                authorEmail, 254
            )
            if (cleanAuthorEmail.isNotEmpty()) put(
                "authorEmail", cleanAuthorEmail
            )
            put("cloudPublished", cloudPublished)
            put("needsRepush", needsRepush)
            // Round 8 Area C (P2): per-item pending owner (local only).
            if (pendingOwnerUserId.isNotBlank()) {
                put("pendingOwnerUserId", pendingOwnerUserId)
            }
        }
    }

    companion object {
        const val MIN_CONFIGURABLE_DAILY_CAP = 3
        const val MAX_CONFIGURABLE_DAILY_CAP = 5
        const val DEFAULT_MAX_SHOWS_PER_DAY = 3
        const val DEFAULT_MAX_SHOWS_PER_WEEK = 21
        // Round 14 Area C (P3-3): hard numeric bounds. A doc
        // carrying maxShowsPerDay=1000000 / priority=Int.MAX /
        // inactiveDays=1000000 was honoured verbatim — the
        // caps, ordering and audience gate all bent to it.
        // Product caps are 5/day and 21/week; priority and
        // the inactive threshold get generous sane ranges.
        const val MAX_SHOWS_PER_DAY_LIMIT = 5
        const val MAX_SHOWS_PER_WEEK_LIMIT = 21
        const val MIN_PRIORITY = -1000
        const val MAX_PRIORITY = 1000
        const val MAX_INACTIVE_DAYS_THRESHOLD = 365
        const val MIN_SHOW_INTERVAL_MILLIS = 10L * 60L * 1000L
        const val DEFAULT_INACTIVE_DAYS_THRESHOLD = 3
        const val ONE_DAY_MILLIS = 24L * 60L * 60L * 1000L

        fun fromJsonObject(obj: JSONObject): AnnouncementItem? {
            // Round 1 Area C: optString turns JSON null into the text
            // "null" — a stored copy with a null field must reload as
            // blank/absent, never as the word null.
            // Round 42 Area C (F23): genuine strings
            // only — optString invented "123"/"true"
            // from numeric/boolean stored fields.
            fun str(key: String, fallback: String = ""): String =
                (obj.opt(key) as? String) ?: fallback
            val rawId = str("id").trim()
            if (rawId.isEmpty()) return null
            // Round 6 Area C (P3): a stored legacy milestone copy
            // ("milestone_0100000") reloads under its canonical id —
            // the variant is not a milestone id any more, so the
            // stored copy was treated as a regular announcement
            // (expiry-pruned, deletable, never completed). The next
            // store write persists the canonical form.
            val id = MilestoneAnnouncementManager.canonicalMilestoneId(rawId) ?: rawId
            // Round 39 Area C (F4): strict booleans on
            // stored reload, like `active` below.
            // optBoolean read cloudPublished="yes"/0 as
            // its default TRUE — a malformed unpublished
            // copy reloaded dispatchable-as-published —
            // and needsRepush="yes" as false, losing the
            // owed re-push. A present non-boolean fails
            // toward pending work: cloudPublished=false,
            // needsRepush=true (the work is preserved
            // and re-pushed, never silently published).
            // Absent keeps the legacy defaults.
            val rawCloudPublished = obj.opt("cloudPublished")
            val cloudPublishedMalformed =
                obj.has("cloudPublished") &&
                    !obj.isNull("cloudPublished") &&
                    rawCloudPublished !is Boolean
            val cloudPublished = when {
                cloudPublishedMalformed -> false
                rawCloudPublished is Boolean -> rawCloudPublished
                else -> true
            }
            val rawNeedsRepush = obj.opt("needsRepush")
            val needsRepush = when {
                cloudPublishedMalformed -> true
                rawNeedsRepush is Boolean -> rawNeedsRepush
                obj.has("needsRepush") &&
                    !obj.isNull("needsRepush") -> true
                else -> false
            }
            // Round 39 Area C (F4): the pending owner is
            // a genuine String of uid length or nobody.
            // optString invented "123" from a numeric
            // owner, and truncate(512) cut an overlong
            // owner into a DIFFERENT identity that could
            // equal another account. Malformed reads as
            // the corrupt sentinel: the pending work is
            // preserved but dispatch/replay/adoption all
            // fail closed, exactly like a corrupt stamp.
            val rawPendingOwner = obj.opt("pendingOwnerUserId")
            val pendingOwnerUserId = when {
                !obj.has("pendingOwnerUserId") ||
                    obj.isNull("pendingOwnerUserId") -> ""
                rawPendingOwner is String &&
                    rawPendingOwner.isBlank() -> ""
                rawPendingOwner is String &&
                    rawPendingOwner.length <= 512 ->
                    rawPendingOwner
                else ->
                    AnnouncementScheduleStore.CORRUPT_OWNER_STAMP
            }
            val dataMap = mutableMapOf<String, Any?>(
                "title" to str("title"),
                "body" to str("body"),
                "imageUrl" to str("imageUrl").takeIf { it.isNotBlank() },
                "buttonText" to str("buttonText").takeIf { it.isNotBlank() },
                "buttonAction" to str("buttonAction", "none"),
                "buttonUrl" to str("buttonUrl").takeIf { it.isNotBlank() },
                // Raw timestamps: an ISO-string start
                // parses in the parser; a JSON-null end
                // is present-but-malformed and expires
                // (fail closed), never open-ended.
                "startAtMillis" to obj.opt("startAtMillis"),
                // Round 47 Area C: NO synthetic
                // endAtMillis here — the MAX
                // open-ended sentinel inserted
                // before the alias loop below sat
                // second in END precedence and
                // shadowed a real endsAt / end_at
                // in the past, reloading an expired
                // stored copy open-ended forever.
                // The sentinel lands after the
                // alias loop, only when no end
                // alias is present at all.
                // Round 14 Area C (P3-3): raw values to the
                // parser, which bounds them — optInt saturated
                // a mega value to Int.MAX and the parser then
                // honoured it as a cap/priority.
                "maxShowsPerDay" to obj.opt("maxShowsPerDay"),
                "maxShowsPerWeek" to obj.opt("maxShowsPerWeek"),
                "priority" to obj.opt("priority"),
                "scheduledAtMillis" to obj.opt("scheduledAtMillis"),
                "targetAudience" to str("targetAudience", AnnouncementAudience.ALL.wireValue),
                "inactiveDaysThreshold" to obj.opt("inactiveDaysThreshold"),
                "isUrgent" to obj.opt("isUrgent"),
                // Fix 297: round-trip the "sirf ek martaba" option.
                "showOnce" to obj.opt("showOnce"),
                // Fix 113 (Round 6 P2-1/P2-3): the parser reads data["active"]
                // and data["updatedAtMillis"] — without these keys a stored
                // copy reloads as active with version 0.
                // Raw: a malformed stored flag fails closed in
                // the parser instead of optBoolean's default.
                "active" to if (obj.has("active")) obj.opt("active") else true,
                "updatedAtMillis" to obj.opt("updatedAtMillis"),
                "authorEmail" to str("authorEmail")
            )
            // Round 46 Area C: alias-only stored
            // copies parse like cloud docs — only
            // canonical startAtMillis /
            // scheduledAtMillis / updatedAtMillis /
            // endAtMillis fed the parser, so a copy
            // carrying start_at / startsAt / beginAt
            // / updated_at / modifiedAt (or an end
            // alias) reloaded with stamp 0 / open-
            // ended while the candidate scan ranked
            // it by the alias. The shared alias
            // lists feed every present key; parser
            // precedence decides. A present null
            // end alias is malformed-expired, like
            // the canonical null above.
            for (key in AnnouncementParser
                .START_TIMESTAMP_ALIASES +
                AnnouncementParser
                    .SCHEDULED_TIMESTAMP_ALIASES +
                AnnouncementParser
                    .UPDATED_TIMESTAMP_ALIASES
            ) {
                if (obj.has(key)) {
                    dataMap[key] = obj.opt(key)
                }
            }
            // Round 58 Area C (F4): a stored
            // copy carrying only a cap /
            // urgent / show-once / inactive
            // alias reloads by it, like the
            // timestamp aliases — canonical
            // keys above are null when
            // absent, so the alias behind
            // them still wins in the parser.
            for (key in listOf(
                "max_shows_per_day", "dailyCap",
                "maxPerDay", "dailyLimit",
                "maxDailyShows", "showsPerDay",
                "daily_cap", "max_per_day",
                "daily_limit", "max_daily_shows",
                "shows_per_day",
                "max-shows-per-day", "daily-cap",
                "max-per-day", "daily-limit",
                "max-daily-shows",
                "shows-per-day", "perDayCap",
                "dayCap", "maxShowsDaily",
                "max_shows_per_week", "weeklyCap",
                "maxPerWeek", "weeklyLimit",
                "maxWeeklyShows", "showsPerWeek",
                "weekly_cap", "max_per_week",
                "weekly_limit",
                "max_weekly_shows",
                "shows_per_week",
                "max-shows-per-week",
                "weekly-cap", "max-per-week",
                "weekly-limit",
                "max-weekly-shows",
                "shows-per-week", "perWeekCap",
                "weekCap", "maxShowsWeekly",
                "dailyMax", "maxDaily", "perDayLimit",
                "limitPerDay", "dayLimit", "showsDaily",
                "daily_max", "max_daily", "per_day_limit",
                "limit_per_day", "day_limit", "shows_daily",
                "daily-max", "max-daily", "per-day-limit",
                "limit-per-day", "day-limit", "shows-daily",
                "weeklyMax", "maxWeekly", "perWeekLimit",
                "limitPerWeek", "weekLimit", "showsWeekly",
                "weekly_max", "max_weekly", "per_week_limit",
                "limit_per_week", "week_limit", "shows_weekly",
                "weekly-max", "max-weekly", "per-week-limit",
                "limit-per-week", "week-limit", "shows-weekly",
                "inactiveDays", "inactive_days",
                "inactive_days_threshold",
                "inactive-days",
                "inactive-days-threshold",
                "urgent", "is_urgent", "is-urgent",
                "show_once", "once",
                "showOnceOnly", "show-once",
                "show-once-only",
                "once_only", "once-only", "singleShow",
                "single_show", "single-show", "oneTimeShow",
                "one_time_show", "one-time-show",
                // Round 60 Area C (F4): the
                // new aliases feed the parser
                // from a stored copy too.
                "dailyAllowance", "maxPer24h", "per24hLimit",
                "impressionsPerDay", "viewsPerDay", "frequencyCapDaily",
                "daily_allowance", "max_per_24h", "per_24h_limit",
                "impressions_per_day", "views_per_day", "frequency_cap_daily",
                "daily-allowance", "max-per-24h", "per-24h-limit",
                "impressions-per-day", "views-per-day", "frequency-cap-daily",
                "weeklyAllowance", "maxPer7d", "per7dLimit",
                "impressionsPerWeek", "viewsPerWeek", "frequencyCapWeekly",
                "weekly_allowance", "max_per_7d", "per_7d_limit",
                "impressions_per_week", "views_per_week", "frequency_cap_weekly",
                "weekly-allowance", "max-per-7d", "per-7d-limit",
                "impressions-per-week", "views-per-week", "frequency-cap-weekly",
                "singleUse", "oneShot", "displayOnce",
                "oncePerUser", "show_one_time", "single_use",
                "one_shot", "display_once", "once_per_user",
                "showOneTime", "single-use", "one-shot",
                "display-once", "once-per-user", "show-one-time",
                "critical", "important", "high_priority",
                "highPriority", "high-priority", "inactiveForDays",
                "daysInactive", "inactivityDays", "lastSeenDays",
                "days_since_active", "inactive_for_days", "days_inactive",
                "inactivity_days", "last_seen_days", "daysSinceActive",
                "inactive-for-days", "days-inactive", "inactivity-days",
                "last-seen-days", "days-since-active",
                // Round 61 Area C (F4): the
                // new aliases feed the parser
                // from a stored copy too.
                "dailyQuota", "quotaPerDay", "capPerDay",
                "displaysPerDay", "impressionsDaily", "viewsDaily",
                "daily_quota", "quota_per_day", "cap_per_day",
                "displays_per_day", "impressions_daily", "views_daily",
                "daily-quota", "quota-per-day", "cap-per-day",
                "displays-per-day", "impressions-daily", "views-daily",
                "weeklyQuota", "quotaPerWeek", "capPerWeek",
                "displaysPerWeek", "impressionsWeekly", "viewsWeekly",
                "weekly_quota", "quota_per_week", "cap_per_week",
                "displays_per_week", "impressions_weekly", "views_weekly",
                "weekly-quota", "quota-per-week", "cap-per-week",
                "displays-per-week", "impressions-weekly", "views-weekly",
                "onceOnly", "onlyOnce", "oneTimeOnly",
                "singleDisplay", "once_only", "only_once",
                "one_time_only", "single_display", "once-only",
                "only-once", "one-time-only", "single-display",
                "isCritical", "priorityHigh", "topPriority",
                "is_critical", "priority_high", "top_priority",
                "is-critical", "priority-high", "top-priority",
                "inactiveThreshold", "daysSinceLastSeen", "idleDays",
                "daysIdle", "absentDays", "inactive_threshold",
                "days_since_last_seen", "idle_days", "days_idle",
                "absent_days", "inactive-threshold", "days-since-last-seen",
                "idle-days", "days-idle", "absent-days",
                // Round 62 Area C (F4): the
                // new aliases feed the parser
                // from a stored copy too.
                "displaysDaily", "frequencyDaily", "dailyFrequency",
                "displays_daily", "frequency_daily", "daily_frequency",
                "displays-daily", "frequency-daily", "daily-frequency",
                "displaysWeekly", "frequencyWeekly", "weeklyFrequency",
                "displays_weekly", "frequency_weekly", "weekly_frequency",
                "displays-weekly", "frequency-weekly", "weekly-frequency",
                "displayOnceOnly", "oneDisplay", "onlyOneDisplay",
                "onceEver", "display_once_only", "one_display",
                "only_one_display", "once_ever", "display-once-only",
                "one-display", "only-one-display", "once-ever",
                "urgentFlag", "priorityUrgent", "highestPriority",
                "maxPriority", "criticalPriority", "isEmergency",
                "urgent_flag", "priority_urgent", "highest_priority",
                "max_priority", "critical_priority", "is_emergency",
                "urgent-flag", "priority-urgent", "highest-priority",
                "max-priority", "critical-priority", "is-emergency",
                "inactiveAfterDays", "daysSinceVisit", "lastActiveDays",
                "daysAway", "awayDays", "dormantDays",
                "daysDormant", "inactivityThreshold", "idleThreshold",
                "absentThreshold", "inactive_after_days", "days_since_visit",
                "last_active_days", "days_away", "away_days",
                "dormant_days", "days_dormant", "inactivity_threshold",
                "idle_threshold", "absent_threshold", "inactive-after-days",
                "days-since-visit", "last-active-days", "days-away",
                "away-days", "dormant-days", "days-dormant",
                "inactivity-threshold", "idle-threshold", "absent-threshold",
                // Round 63 Area C (F4): every
                // new cap / once / urgent /
                // targeting alias likewise.
                "dailyImpressions", "daily_impressions", "daily-impressions",
                "dailyViews", "daily_views", "daily-views",
                "dailyShows", "daily_shows", "daily-shows",
                "limitDaily", "limit_daily", "limit-daily",
                "capDaily", "cap_daily", "cap-daily",
                "weeklyImpressions", "weekly_impressions", "weekly-impressions",
                "weeklyViews", "weekly_views", "weekly-views",
                "weeklyShows", "weekly_shows", "weekly-shows",
                "limitWeekly", "limit_weekly", "limit-weekly",
                "capWeekly", "cap_weekly", "cap-weekly",
                "showOnlyOnce", "show_only_once", "show-only-once",
                "oneShow", "one_show", "one-show",
                "onlyOneShow", "only_one_show", "only-one-show",
                "displayOneTime", "display_one_time", "display-one-time",
                "oneTimeDisplay", "one_time_display", "one-time-display",
                "urgentPriority", "urgent_priority", "urgent-priority",
                "priorityCritical", "priority_critical", "priority-critical",
                "emergencyFlag", "emergency_flag", "emergency-flag",
                "criticalFlag", "critical_flag", "critical-flag",
                "daysAbsent", "days_absent", "days-absent",
                "offlineDays", "offline_days", "offline-days",
                "daysOffline", "days_offline", "days-offline",
                "idleForDays", "idle_for_days", "idle-for-days",
                // Round 64 Area C (F3): every
                // new cap / once / urgent /
                // targeting alias likewise.
                "quotaDaily", "quota_daily", "quota-daily",
                "dailyDisplayLimit", "daily_display_limit", "daily-display-limit",
                "maxImpressionsDaily", "max_impressions_daily", "max-impressions-daily",
                "quotaWeekly", "quota_weekly", "quota-weekly",
                "weeklyDisplayLimit", "weekly_display_limit", "weekly-display-limit",
                "maxImpressionsWeekly", "max_impressions_weekly", "max-impressions-weekly",
                "oneTime", "one_time", "one-time",
                "singleTime", "single_time", "single-time",
                "showSingleTime", "show_single_time", "show-single-time",
                "displaySingle", "display_single", "display-single",
                "emergency", "isImportant", "is_important",
                "is-important", "importantFlag", "important_flag",
                "important-flag", "priorityEmergency", "priority_emergency",
                "priority-emergency", "absentForDays", "absent_for_days",
                "absent-for-days", "offlineForDays", "offline_for_days",
                "offline-for-days", "awayForDays", "away_for_days",
                "away-for-days", "dormantForDays", "dormant_for_days",
                "dormant-for-days", "daysSinceLastActive", "days_since_last_active",
                "days-since-last-active", "daysSinceLastVisit", "days_since_last_visit",
                "days-since-last-visit", "lastVisitDays", "last_visit_days",
                "last-visit-days"
            )) {
                if (obj.has(key)) {
                    dataMap[key] = obj.opt(key)
                }
            }
            for (key in AnnouncementParser
                .END_TIMESTAMP_ALIASES
            ) {
                if (obj.has(key)) {
                    dataMap[key] =
                        if (obj.isNull(key)) {
                            0L
                        } else {
                            obj.opt(key)
                        }
                }
            }
            // Open-ended only when the stored copy
            // carries no end alias whatsoever; a
            // present alias (even malformed/null,
            // judged fail-closed by the parser)
            // is never shadowed by the sentinel.
            if (AnnouncementParser
                    .END_TIMESTAMP_ALIASES
                    .none { obj.has(it) }
            ) {
                dataMap["endAtMillis"] = Long.MAX_VALUE
            }
            val item = AnnouncementParser.parseAnnouncementDocument(
                id = id,
                data = dataMap,
                allowInactiveOrExpired = true
            ) ?: return null
            return item.copy(
                cloudPublished = cloudPublished,
                needsRepush = needsRepush,
                pendingOwnerUserId = pendingOwnerUserId
            )
        }
    }
}

/**
 * Round 16 Area C (P3-7): an audience dateKey counts only
 * when it is a REAL date not after today. String comparison
 * alone let malformed keys ("2026-13-45", "abc", restored
 * junk) through as "past days": their parse failed, the
 * day-end cap fell back to Long.MAX_VALUE, and the row's
 * updatedAt (stamped now by a History edit) became
 * lastActive = now — the inactive-days audience could
 * never match that user again.
 */
internal fun isValidAudienceDateKey(dateKey: String, todayKey: String): Boolean {
    val parsed = runCatching { LocalDate.parse(dateKey) }.getOrNull()
        ?: return false
    // Canonical form only: "2026-1-5" parses but never
    // string-compares like a real key.
    if (parsed.toString() != dateKey) return false
    return dateKey <= todayKey
}

/**
 * Round 16 Area C (P3-7): one past day's activity stamp,
 * capped at that day's end (Fix R2-S-P3-1), or null when
 * the dateKey is malformed — never an uncapped updatedAt.
 */
internal fun cappedPastDayActivityMillis(
    dateKey: String,
    updatedAtMillis: Long,
    zoneId: ZoneId
): Long? {
    val date = runCatching { LocalDate.parse(dateKey) }.getOrNull()
        ?: return null
    if (date.toString() != dateKey) return null
    val dateStartMillis = date.atStartOfDay(zoneId).toInstant().toEpochMilli()
    val dayEndMillis = date.plusDays(1).atStartOfDay(zoneId)
        .toInstant().toEpochMilli() - 1L
    return maxOf(minOf(updatedAtMillis, dayEndMillis), dateStartMillis)
}

object AnnouncementParser {

    // Round 46 Area C: ONE timestamp alias table
    // per field, in parser precedence order —
    // the document parser, the stored-copy
    // reload (fromJsonObject) and the candidate
    // scan all read these lists, so an alias one
    // side reads can never rank/parse 0 on
    // another.
    internal val SCHEDULED_TIMESTAMP_ALIASES = listOf(
        "scheduledAt", "scheduledAtMillis",
        "scheduled_at", "sendAt", "send_at",
        "scheduleAt", "scheduled_at_millis",
        "sendAtMillis", "publishAt", "publish_at"
    )
    internal val START_TIMESTAMP_ALIASES = listOf(
        "startAt", "startAtMillis", "start_at",
        "startsAt", "starts_at", "start_at_millis",
        "beginAt"
    )
    internal val END_TIMESTAMP_ALIASES = listOf(
        "endAt", "endAtMillis", "end_at", "endsAt",
        "ends_at", "end_at_millis", "expireAt",
        "expiresAt", "expires_at"
    )
    internal val UPDATED_TIMESTAMP_ALIASES = listOf(
        "updatedAt", "updatedAtMillis",
        "updated_at", "updated_at_millis",
        "modifiedAt", "lastModified"
    )

    // Fix 71: central tombstone check — a doc the owner deleted.
    // Round 14 Area C (P3-3): fail CLOSED on a malformed flag —
    // deleted=1 / "yes" / a list used to read as not-deleted
    // and resurrect the announcement. Only a recognised
    // false form (false / 0 / "false" / "no" / "off") is live.
    fun isDeletedDocument(data: Map<String, Any?>?): Boolean {
        if (data == null) return false
        // Round 42 Area C (F17): deleted aliases and
        // a deleted/retracted status read like the
        // canonical flag, fail closed on malformed.
        for (key in listOf(
            "deleted", "isDeleted", "is_deleted"
        )) {
            if (!data.containsKey(key)) continue
            val deleted = when (val flag = data[key]) {
                null -> false
                is Boolean -> flag
                is Number -> flag.toDouble() != 0.0
                is String -> flag.trim()
                    .lowercase(Locale.US) !in
                    setOf("", "false", "0", "no", "off")
                else -> true
            }
            if (deleted) return true
        }
        // A present deletedAt stamp is a deletion,
        // unless it carries a recognised false form.
        if (data.containsKey("deletedAt") &&
            data["deletedAt"] != null
        ) {
            val stamp = data["deletedAt"]
            val falseForm = stamp == false ||
                (stamp is Number && stamp.toDouble() == 0.0) ||
                (stamp is String && stamp.trim()
                    .lowercase(Locale.US) in
                    setOf("", "false", "0", "no", "off"))
            if (!falseForm) return true
        }
        for (key in listOf("status", "state")) {
            val status = (data[key] as? String)?.trim()
                ?.lowercase(Locale.US)
                ?.replace('-', '_')?.replace(' ', '_')
            if (status in setOf(
                    "deleted", "retracted", "removed"
                )
            ) return true
        }
        return false
    }

    // Round 14 Area C (P3-3): active fails CLOSED. Every
    // present flag (active/isActive/enabled) is examined: a
    // malformed value ("paused", 2, a list) or any explicit
    // inactive form makes the item inactive; only recognised
    // true forms (or no flag at all, the legacy meaning) are
    // active. Before, the first non-null flag won and every
    // unrecognised value read as active.
    internal fun isExplicitlyInactive(data: Map<String, Any?>): Boolean {
        val flags = listOf(
            "active", "isActive", "is_active", "enabled"
        )
            .filter { data.containsKey(it) && data[it] != null }
            .map { data[it] }
        // Round 42 Area C (F17): status/state judged
        // like active — paused/draft/archived is
        // inactive, an unrecognised status fails
        // closed, recognised live forms pass.
        for (key in listOf("status", "state")) {
            if (!data.containsKey(key) ||
                data[key] == null
            ) continue
            val status = (data[key] as? String)?.trim()
                ?.lowercase(Locale.US)
                ?.replace('-', '_')?.replace(' ', '_')
            if (status !in setOf(
                    "active", "published", "live", "sent",
                    "enabled", "visible", "shown", ""
                )
            ) return true
        }
        if (flags.isEmpty()) return false
        return flags.any { flag ->
            when (flag) {
                is Boolean -> !flag
                is Number -> flag.toDouble() != 1.0
                is String -> flag.trim().lowercase(Locale.US) !in
                    setOf(
                        "true", "1", "yes", "on", "active",
                        "enabled", "published", "live"
                    )
                else -> true
            }
        }
    }

    // Round 14 Area C (P3-3): audience fails CLOSED. A
    // present-but-malformed audience (number, list, a
    // targeting map with no type, conflicting targeted
    // values) is UNKNOWN (never eligible), never ALL. Blank
    // values keep the legacy meaning; a targeted value wins
    // over a stray "all" beside it.
    internal fun parseTargetAudience(data: Map<String, Any?>): AnnouncementAudience {
        // Round 31 Area C (P4): BOTH maps are read. The
        // old targeting-?:-audience pick silently ignored
        // an audience map sitting beside a targeting map,
        // so a doc carrying both (one targeted, one
        // conflicting) parsed as the targeting value
        // alone. No precedence: both values join the
        // present list and the conflict rule below fails
        // closed (UNKNOWN) on two different targeted
        // audiences, exactly like the scalar aliases.
        val targetMaps = listOfNotNull(
            data["targeting"] as? Map<*, *>,
            data["audience"] as? Map<*, *>
        )
        val present = mutableListOf<Any?>()
        targetMaps.forEach { targetMap ->
            listOf("type", "targetAudience").forEach { key ->
                if (targetMap.containsKey(key) && targetMap[key] != null) {
                    present.add(targetMap[key])
                }
            }
        }
        listOf(
            "targetAudience", "target_audience", "audience",
            "targetType", "target_type"
        ).forEach { key ->
            val value = data[key]
            // The audience MAP itself is the targeting map,
            // already read above — not a malformed scalar.
            if (data.containsKey(key) && value != null && value !is Map<*, *>) {
                present.add(value)
            }
        }
        // A targeting container with no readable type is a
        // targeted announcement we cannot classify.
        val hasTargetingContainer = data["targeting"] != null ||
            data["audience"] is Map<*, *>
        if (present.isEmpty()) {
            return if (hasTargetingContainer) {
                AnnouncementAudience.UNKNOWN
            } else {
                AnnouncementAudience.ALL
            }
        }
        val parsed = present.map { raw ->
            when (raw) {
                is String -> if (raw.isBlank()) null
                    else AnnouncementAudience.fromString(raw)
                else -> AnnouncementAudience.UNKNOWN
            }
        }.filterNotNull().distinct()
        return when {
            parsed.isEmpty() -> AnnouncementAudience.ALL
            AnnouncementAudience.UNKNOWN in parsed ->
                AnnouncementAudience.UNKNOWN
            parsed.size == 1 -> parsed.single()
            // "all" beside a targeted value: targeted wins.
            parsed.count { it != AnnouncementAudience.ALL } == 1 ->
                parsed.single { it != AnnouncementAudience.ALL }
            // Two different targeted audiences conflict.
            else -> AnnouncementAudience.UNKNOWN
        }
    }

    fun parseAnnouncementDocument(
        id: String,
        data: Map<String, Any?>?,
        allowInactiveOrExpired: Boolean = false
    ): AnnouncementItem? {
        // Round 37 Area C (F4): an id past the uniform
        // bound (see OrderedIdListStore) is rejected
        // whole at parse — stored, Firestore and FCM
        // copies all land here, so nothing longer than
        // a tombstone can hold ever shows or stores.
        // Round 39 Area C (F3): invalid FORM too
        // ("a/b" / "." / "__x__"), not just length.
        if (!OrderedIdListStore.isStorableAnnouncementId(id) ||
            data == null || data.isEmpty()
        ) return null

        // Fix 71: a tombstoned announcement (owner deleted) is never a live
        // announcement, whatever the caller asked for — not even for the
        // direct-by-id fetch or the FCM parse. Every reader then treats it
        // as absent, exactly like a hard-deleted doc.
        if (isDeletedDocument(data)) return null

        val isExplicitlyInactive = isExplicitlyInactive(data)
        if (isExplicitlyInactive && !allowInactiveOrExpired) return null

        // Round 13 Area C (P3-2): bounded at parse (see caps).
        // Round 16 Area C (P3-5): first NON-BLANK / first VALID
        // alias wins — a blank or invalid primary field used
        // to shadow the real alias beside it.
        // Round 52 Area A (P4): title/body/button
        // were the cloud display strings still
        // bypassing the format/bidi strip — an RLO
        // in a cloud announcement spoofed the
        // dialog/notification title and TalkBack.
        // Same ONE strip as config/update text;
        // title/button are single-line labels, body
        // keeps its legit newlines (strip is Cf).
        // A controls-only title/body now reads
        // empty and the both-empty reject below
        // still fires.
        // Round 53 Area A (F1): clean-then-select
        // (see firstCleanSingleLineString) — a
        // controls-only title/body alias no longer
        // shadows the real alias beside it.
        val title = firstCleanSingleLineString(
            data["title"], data["heading"],
            data["headline"], data["name"],
            data["subject"]
        ).orEmpty()
            .truncateSurrogateSafe(MAX_ANNOUNCEMENT_TITLE_LENGTH)
        val body = firstCleanMultilineString(
            data["body"], data["message"],
            data["description"], data["text"],
            data["content"], data["details"]
        ).orEmpty()
            .truncateSurrogateSafe(MAX_ANNOUNCEMENT_BODY_LENGTH)
        if (title.isEmpty() && body.isEmpty()) return null

        // Round 18 Area C (P3-1): a valid https alias wins;
        // a lone pre-policy http image is preserved in
        // storage (never loaded — banner surfaces gate on
        // strict https) instead of being silently dropped.
        val cleanImageUrl = firstStoredAnnouncementUrl(
            data["imageUrl"], data["image_url"],
            data["pictureUrl"], data["picture_url"],
            data["bannerUrl"], data["banner_url"],
            data["image"], data["imageURL"],
            data["banner"], data["coverUrl"],
            data["cover_url"], data["thumbnailUrl"],
            data["thumbnail_url"], data["photoUrl"],
            data["photo_url"]
        )

        // Round 53 Area A (F1): BOTH button maps are
        // alias sources — a present-but-controls-only
        // (or bogus-action / dead-url) "button" map
        // shadowed a real "cta" map whole because
        // only one map was ever read. Button-map
        // fields still win over cta-map fields, which
        // still win over the top-level aliases, and
        // every field is judged after its clean /
        // validity check, first usable alias wins.
        val buttonMap = data["button"] as? Map<*, *>
        val ctaMap = data["cta"] as? Map<*, *>
        val cleanButtonText = firstCleanSingleLineString(
            buttonMap?.get("text"), buttonMap?.get("label"),
            buttonMap?.get("title"),
            ctaMap?.get("text"), ctaMap?.get("label"),
            ctaMap?.get("title"),
            data["buttonText"], data["button_text"],
            data["buttonLabel"], data["button_label"],
            data["ctaText"], data["cta_text"],
            data["label"]
        )?.truncateSurrogateSafe(MAX_ANNOUNCEMENT_BUTTON_LENGTH)

        // Round 41 Area C (NEW7): first recognised
        // alias wins; explicit "none" is recognised.
        val rawButtonAction = firstRecognisedButtonAction(
            buttonMap?.get("action"), buttonMap?.get("type"),
            ctaMap?.get("action"), ctaMap?.get("type"),
            data["buttonAction"], data["button_action"],
            data["action"], data["ctaAction"],
            data["cta_action"]
        )

        // Round 18 Area C (P3-1): same preservation for the
        // button link — stored, never opened (hasActionButton
        // / LINK execution gate on strict https).
        val cleanButtonUrl = firstStoredAnnouncementUrl(
            buttonMap?.get("url"), buttonMap?.get("link"),
            buttonMap?.get("href"),
            ctaMap?.get("url"), ctaMap?.get("link"),
            ctaMap?.get("href"),
            data["buttonUrl"], data["button_url"],
            data["linkUrl"], data["url"], data["link"],
            data["ctaUrl"], data["cta_url"],
            data["button_link"], data["href"]
        )

        val effectiveButtonText = when {
            cleanButtonText != null -> cleanButtonText
            cleanButtonUrl != null && (rawButtonAction.isNullOrBlank() || AnnouncementAction.fromString(rawButtonAction) == AnnouncementAction.LINK) -> "Join"
            else -> null
        }

        val parsedAction = when {
            effectiveButtonText == null -> AnnouncementAction.NONE
            rawButtonAction.isNullOrBlank() && cleanButtonUrl != null -> AnnouncementAction.LINK
            else -> AnnouncementAction.fromString(rawButtonAction)
        }

        val effectiveAction = if (parsedAction == AnnouncementAction.LINK && cleanButtonUrl == null) {
            AnnouncementAction.NONE
        } else {
            parsedAction
        }

        val scheduledAtMillis = parseTimestampAlias(
            SCHEDULED_TIMESTAMP_ALIASES.map { data[it] },
            defaultMillis = 0L
        )
        val rawStartAtMillis = parseTimestampAlias(
            START_TIMESTAMP_ALIASES.map { data[it] },
            defaultMillis = 0L
        )
        val startAtMillis = if (rawStartAtMillis > 0L) rawStartAtMillis else scheduledAtMillis
        val effectiveStartMillis = maxOf(startAtMillis, scheduledAtMillis)

        val endAtMillis = parseTimestampAlias(
            END_TIMESTAMP_ALIASES.map { data[it] },
            defaultMillis = Long.MAX_VALUE,
            // Round 14 Area C (P3-1): ONLY the end keeps the
            // open-ended Long.MAX_VALUE sentinel.
            preserveOpenEnded = true,
            // Round 29 Area C (P3): fail closed — an
            // explicit present-but-non-positive/malformed
            // end is expired (0), not open-ended forever.
            // Only an ABSENT end keeps the sentinel. (This
            // supersedes the Round 18 open-ended-malformed
            // reading; the scoped fetch still covers those
            // docs, the parser now expires them.)
            failClosedWhenPresent = true
        )
        if (!allowInactiveOrExpired && endAtMillis < effectiveStartMillis) return null

        val maxShowsPerDay = parseBoundedIntAlias(
            listOf(
                data["maxShowsPerDay"],
                data["max_shows_per_day"],
                data["dailyCap"], data["maxPerDay"],
                // Round 56 Area C (F12):
                // dailyLimit / maxDailyShows /
                // showsPerDay name the same cap.
                data["dailyLimit"],
                data["maxDailyShows"],
                data["showsPerDay"],
                // Round 57 Area C (F12):
                // snake_case twins of every
                // daily cap alias.
                data["daily_cap"],
                data["max_per_day"],
                data["daily_limit"],
                data["max_daily_shows"],
                data["shows_per_day"],
                // Round 58 Area C (F4): kebab
                // twins and perDayCap / dayCap
                // / maxShowsDaily name the
                // same daily cap.
                data["max-shows-per-day"],
                data["daily-cap"],
                data["max-per-day"],
                data["daily-limit"],
                data["max-daily-shows"],
                data["shows-per-day"],
                data["perDayCap"], data["dayCap"],
                data["maxShowsDaily"],
                // Round 59 Area C (F4):
                // dailyMax / maxDaily /
                // perDayLimit / limitPerDay /
                // dayLimit / showsDaily and
                // their snake/kebab twins.
                data["dailyMax"], data["maxDaily"], data["perDayLimit"],
                data["limitPerDay"], data["dayLimit"], data["showsDaily"],
                data["daily_max"], data["max_daily"], data["per_day_limit"],
                data["limit_per_day"], data["day_limit"], data["shows_daily"],
                data["daily-max"], data["max-daily"], data["per-day-limit"],
                data["limit-per-day"], data["day-limit"], data["shows-daily"],
                // Round 60 Area C (F4):
                // dailyAllowance / maxPer24h /
                // per24hLimit / impressions /
                // viewsPerDay / frequencyCapDaily
                // and twins.
                data["dailyAllowance"], data["maxPer24h"], data["per24hLimit"],
                data["impressionsPerDay"], data["viewsPerDay"], data["frequencyCapDaily"],
                data["daily_allowance"], data["max_per_24h"], data["per_24h_limit"],
                data["impressions_per_day"], data["views_per_day"], data["frequency_cap_daily"],
                data["daily-allowance"], data["max-per-24h"], data["per-24h-limit"],
                data["impressions-per-day"], data["views-per-day"], data["frequency-cap-daily"],
                // Round 61 Area C (F4):
                // dailyQuota / quotaPerDay /
                // capPerDay / displaysPerDay /
                // impressionsDaily /
                // viewsDaily and twins.
                data["dailyQuota"], data["quotaPerDay"], data["capPerDay"],
                data["displaysPerDay"], data["impressionsDaily"], data["viewsDaily"],
                data["daily_quota"], data["quota_per_day"], data["cap_per_day"],
                data["displays_per_day"], data["impressions_daily"], data["views_daily"],
                data["daily-quota"], data["quota-per-day"], data["cap-per-day"],
                data["displays-per-day"], data["impressions-daily"], data["views-daily"],
                // Round 62 Area C (F4):
                // displaysDaily /
                // frequencyDaily /
                // dailyFrequency and twins.
                data["displaysDaily"], data["frequencyDaily"], data["dailyFrequency"],
                data["displays_daily"], data["frequency_daily"], data["daily_frequency"],
                data["displays-daily"], data["frequency-daily"], data["daily-frequency"],
                // Round 63 Area C (F4):
                // dailyImpressions /
                // dailyViews / dailyShows /
                // limitDaily / capDaily.
                data["dailyImpressions"], data["daily_impressions"], data["daily-impressions"],
                data["dailyViews"], data["daily_views"], data["daily-views"],
                data["dailyShows"], data["daily_shows"], data["daily-shows"],
                data["limitDaily"], data["limit_daily"], data["limit-daily"],
                data["capDaily"], data["cap_daily"], data["cap-daily"],
                // Round 64 Area C (F3):
                // quotaDaily /
                // dailyDisplayLimit /
                // maxImpressionsDaily.
                data["quotaDaily"], data["quota_daily"], data["quota-daily"],
                data["dailyDisplayLimit"], data["daily_display_limit"], data["daily-display-limit"],
                data["maxImpressionsDaily"], data["max_impressions_daily"], data["max-impressions-daily"]
            ),
            minVal = 1,
            maxVal = AnnouncementItem.MAX_SHOWS_PER_DAY_LIMIT,
            // Fix 167 (Round 10 L4-P3-1): the doc's cap is authoritative.
            // The old fallback was the VIEWING phone's local setting
            // (configuredMaxShowsPerDay) — a phone set to 5 let a
            // 3/day announcement show 5 times. A doc carrying no cap
            // gets the product default (3), never the local setting.
            defaultVal = AnnouncementItem.DEFAULT_MAX_SHOWS_PER_DAY
        )
        val maxShowsPerWeek = parseBoundedIntAlias(
            listOf(
                data["maxShowsPerWeek"],
                data["max_shows_per_week"],
                data["weeklyCap"], data["maxPerWeek"],
                // Round 56 Area C (F12): the
                // weekly twins.
                data["weeklyLimit"],
                data["maxWeeklyShows"],
                data["showsPerWeek"],
                // Round 57 Area C (F12):
                // snake_case weekly twins.
                data["weekly_cap"],
                data["max_per_week"],
                data["weekly_limit"],
                data["max_weekly_shows"],
                data["shows_per_week"],
                // Round 58 Area C (F4): kebab
                // weekly twins and perWeekCap
                // / weekCap / maxShowsWeekly.
                data["max-shows-per-week"],
                data["weekly-cap"],
                data["max-per-week"],
                data["weekly-limit"],
                data["max-weekly-shows"],
                data["shows-per-week"],
                data["perWeekCap"],
                data["weekCap"],
                data["maxShowsWeekly"],
                // Round 59 Area C (F4): the
                // weekly twins.
                data["weeklyMax"], data["maxWeekly"], data["perWeekLimit"],
                data["limitPerWeek"], data["weekLimit"], data["showsWeekly"],
                data["weekly_max"], data["max_weekly"], data["per_week_limit"],
                data["limit_per_week"], data["week_limit"], data["shows_weekly"],
                data["weekly-max"], data["max-weekly"], data["per-week-limit"],
                data["limit-per-week"], data["week-limit"], data["shows-weekly"],
                // Round 60 Area C (F4): the
                // weekly twins.
                data["weeklyAllowance"], data["maxPer7d"], data["per7dLimit"],
                data["impressionsPerWeek"], data["viewsPerWeek"], data["frequencyCapWeekly"],
                data["weekly_allowance"], data["max_per_7d"], data["per_7d_limit"],
                data["impressions_per_week"], data["views_per_week"], data["frequency_cap_weekly"],
                data["weekly-allowance"], data["max-per-7d"], data["per-7d-limit"],
                data["impressions-per-week"], data["views-per-week"], data["frequency-cap-weekly"],
                // Round 61 Area C (F4): the
                // weekly twins.
                data["weeklyQuota"], data["quotaPerWeek"], data["capPerWeek"],
                data["displaysPerWeek"], data["impressionsWeekly"], data["viewsWeekly"],
                data["weekly_quota"], data["quota_per_week"], data["cap_per_week"],
                data["displays_per_week"], data["impressions_weekly"], data["views_weekly"],
                data["weekly-quota"], data["quota-per-week"], data["cap-per-week"],
                data["displays-per-week"], data["impressions-weekly"], data["views-weekly"],
                // Round 62 Area C (F4): the
                // weekly twins.
                data["displaysWeekly"], data["frequencyWeekly"], data["weeklyFrequency"],
                data["displays_weekly"], data["frequency_weekly"], data["weekly_frequency"],
                data["displays-weekly"], data["frequency-weekly"], data["weekly-frequency"],
                // Round 63 Area C (F4): the
                // weekly twins.
                data["weeklyImpressions"], data["weekly_impressions"], data["weekly-impressions"],
                data["weeklyViews"], data["weekly_views"], data["weekly-views"],
                data["weeklyShows"], data["weekly_shows"], data["weekly-shows"],
                data["limitWeekly"], data["limit_weekly"], data["limit-weekly"],
                data["capWeekly"], data["cap_weekly"], data["cap-weekly"],
                // Round 64 Area C (F3): the
                // weekly twins.
                data["quotaWeekly"], data["quota_weekly"], data["quota-weekly"],
                data["weeklyDisplayLimit"], data["weekly_display_limit"], data["weekly-display-limit"],
                data["maxImpressionsWeekly"], data["max_impressions_weekly"], data["max-impressions-weekly"]
            ),
            minVal = 1,
            maxVal = AnnouncementItem.MAX_SHOWS_PER_WEEK_LIMIT,
            defaultVal = AnnouncementItem.DEFAULT_MAX_SHOWS_PER_WEEK
        )
        val priority = parseBoundedInt(
            data["priority"],
            minVal = AnnouncementItem.MIN_PRIORITY,
            maxVal = AnnouncementItem.MAX_PRIORITY,
            defaultVal = 0
        )

        // Round 31 Area C (P4): threshold aliases read
        // from BOTH maps, like parseTargetAudience — an
        // audience map's days beside a targeting map was
        // silently ignored. First present alias wins
        // (targeting map first, then audience map).
        val targetMaps = listOfNotNull(
            data["targeting"] as? Map<*, *>,
            data["audience"] as? Map<*, *>
        )
        val targetAudience = parseTargetAudience(data)

        val inactiveDaysThreshold = parseBoundedIntAlias(
            targetMaps.flatMap { targetMap ->
                listOf(
                    targetMap["inactiveDays"],
                    targetMap["inactiveDaysThreshold"],
                    targetMap["days"],
                    // Round 58 Area C (F4).
                    targetMap["inactive-days"],
                    targetMap["inactive-days-threshold"],
                    // Round 59 Area C (F4):
                    // snake twins and a bare
                    // threshold inside the
                    // targeting/audience map.
                    targetMap["inactive_days"],
                    targetMap["inactive_days_threshold"],
                    targetMap["threshold"],
                    // Round 60 Area C (F4):
                    // inactiveForDays /
                    // daysInactive /
                    // inactivityDays /
                    // lastSeenDays /
                    // days_since_active twins.
                    targetMap["inactiveForDays"], targetMap["daysInactive"],
                    targetMap["inactivityDays"], targetMap["lastSeenDays"],
                    targetMap["days_since_active"], targetMap["inactive_for_days"],
                    targetMap["days_inactive"], targetMap["inactivity_days"],
                    targetMap["last_seen_days"], targetMap["daysSinceActive"],
                    targetMap["inactive-for-days"], targetMap["days-inactive"],
                    targetMap["inactivity-days"], targetMap["last-seen-days"],
                    targetMap["days-since-active"],
                    // Round 61 Area C (F4):
                    // inactiveThreshold /
                    // daysSinceLastSeen /
                    // idleDays / daysIdle /
                    // absentDays twins.
                    targetMap["inactiveThreshold"], targetMap["daysSinceLastSeen"], targetMap["idleDays"],
                    targetMap["daysIdle"], targetMap["absentDays"], targetMap["inactive_threshold"],
                    targetMap["days_since_last_seen"], targetMap["idle_days"], targetMap["days_idle"],
                    targetMap["absent_days"], targetMap["inactive-threshold"], targetMap["days-since-last-seen"],
                    targetMap["idle-days"], targetMap["days-idle"], targetMap["absent-days"],
                    // Round 62 Area C (F4):
                    // inactiveAfterDays /
                    // daysSinceVisit /
                    // lastActiveDays / daysAway /
                    // awayDays / dormantDays /
                    // daysDormant /
                    // inactivityThreshold /
                    // idleThreshold /
                    // absentThreshold twins.
                    targetMap["inactiveAfterDays"], targetMap["daysSinceVisit"], targetMap["lastActiveDays"],
                    targetMap["daysAway"], targetMap["awayDays"], targetMap["dormantDays"],
                    targetMap["daysDormant"], targetMap["inactivityThreshold"], targetMap["idleThreshold"],
                    targetMap["absentThreshold"], targetMap["inactive_after_days"], targetMap["days_since_visit"],
                    targetMap["last_active_days"], targetMap["days_away"], targetMap["away_days"],
                    targetMap["dormant_days"], targetMap["days_dormant"], targetMap["inactivity_threshold"],
                    targetMap["idle_threshold"], targetMap["absent_threshold"], targetMap["inactive-after-days"],
                    targetMap["days-since-visit"], targetMap["last-active-days"], targetMap["days-away"],
                    targetMap["away-days"], targetMap["dormant-days"], targetMap["days-dormant"],
                    targetMap["inactivity-threshold"], targetMap["idle-threshold"], targetMap["absent-threshold"],
                    // Round 63 Area C (F4):
                    // daysAbsent / offlineDays /
                    // daysOffline / idleForDays.
                    targetMap["daysAbsent"], targetMap["days_absent"], targetMap["days-absent"],
                    targetMap["offlineDays"], targetMap["offline_days"], targetMap["offline-days"],
                    targetMap["daysOffline"], targetMap["days_offline"], targetMap["days-offline"],
                    targetMap["idleForDays"], targetMap["idle_for_days"], targetMap["idle-for-days"],
                    // Round 64 Area C (F3):
                    // absentForDays /
                    // offlineForDays /
                    // awayForDays /
                    // dormantForDays /
                    // daysSinceLastActive /
                    // daysSinceLastVisit /
                    // lastVisitDays.
                    targetMap["absentForDays"], targetMap["absent_for_days"], targetMap["absent-for-days"],
                    targetMap["offlineForDays"], targetMap["offline_for_days"], targetMap["offline-for-days"],
                    targetMap["awayForDays"], targetMap["away_for_days"], targetMap["away-for-days"],
                    targetMap["dormantForDays"], targetMap["dormant_for_days"], targetMap["dormant-for-days"],
                    targetMap["daysSinceLastActive"], targetMap["days_since_last_active"], targetMap["days-since-last-active"],
                    targetMap["daysSinceLastVisit"], targetMap["days_since_last_visit"], targetMap["days-since-last-visit"],
                    targetMap["lastVisitDays"], targetMap["last_visit_days"], targetMap["last-visit-days"]
                )
            } + listOf(
                data["inactiveDays"], data["inactive_days"],
                data["inactiveDaysThreshold"],
                data["inactive_days_threshold"],
                // Round 58 Area C (F4): kebab
                // inactive-days twins.
                data["inactive-days"],
                data["inactive-days-threshold"],
                data["inactiveForDays"], data["daysInactive"], data["inactivityDays"],
                data["lastSeenDays"], data["days_since_active"], data["inactive_for_days"],
                data["days_inactive"], data["inactivity_days"], data["last_seen_days"],
                data["daysSinceActive"], data["inactive-for-days"], data["days-inactive"],
                data["inactivity-days"], data["last-seen-days"], data["days-since-active"],
                data["inactiveThreshold"], data["daysSinceLastSeen"], data["idleDays"],
                data["daysIdle"], data["absentDays"], data["inactive_threshold"],
                data["days_since_last_seen"], data["idle_days"], data["days_idle"],
                data["absent_days"], data["inactive-threshold"], data["days-since-last-seen"],
                data["idle-days"], data["days-idle"], data["absent-days"],
                data["inactiveAfterDays"], data["daysSinceVisit"], data["lastActiveDays"],
                data["daysAway"], data["awayDays"], data["dormantDays"],
                data["daysDormant"], data["inactivityThreshold"], data["idleThreshold"],
                data["absentThreshold"], data["inactive_after_days"], data["days_since_visit"],
                data["last_active_days"], data["days_away"], data["away_days"],
                data["dormant_days"], data["days_dormant"], data["inactivity_threshold"],
                data["idle_threshold"], data["absent_threshold"], data["inactive-after-days"],
                data["days-since-visit"], data["last-active-days"], data["days-away"],
                data["away-days"], data["dormant-days"], data["days-dormant"],
                data["inactivity-threshold"], data["idle-threshold"], data["absent-threshold"],
                // Round 63 Area C (F4).
                data["daysAbsent"], data["days_absent"], data["days-absent"],
                data["offlineDays"], data["offline_days"], data["offline-days"],
                data["daysOffline"], data["days_offline"], data["days-offline"],
                data["idleForDays"], data["idle_for_days"], data["idle-for-days"],
                // Round 64 Area C (F3).
                data["absentForDays"], data["absent_for_days"], data["absent-for-days"],
                data["offlineForDays"], data["offline_for_days"], data["offline-for-days"],
                data["awayForDays"], data["away_for_days"], data["away-for-days"],
                data["dormantForDays"], data["dormant_for_days"], data["dormant-for-days"],
                data["daysSinceLastActive"], data["days_since_last_active"], data["days-since-last-active"],
                data["daysSinceLastVisit"], data["days_since_last_visit"], data["days-since-last-visit"],
                data["lastVisitDays"], data["last_visit_days"], data["last-visit-days"]
            ),
            minVal = 1,
            maxVal = AnnouncementItem.MAX_INACTIVE_DAYS_THRESHOLD,
            defaultVal = AnnouncementItem.DEFAULT_INACTIVE_DAYS_THRESHOLD
        )

        val isUrgent = parseBooleanFlagAlias(
            listOf(
                data["isUrgent"], data["urgent"],
                data["is_urgent"],
                // Round 58 Area C (F4).
                data["is-urgent"],
                // Round 60 Area C (F4):
                // critical / important /
                // high_priority name urgent.
                data["critical"], data["important"], data["high_priority"],
                data["highPriority"], data["high-priority"],
                // Round 61 Area C (F4):
                // isCritical / priorityHigh /
                // topPriority name urgent.
                data["isCritical"], data["priorityHigh"], data["topPriority"],
                data["is_critical"], data["priority_high"], data["top_priority"],
                data["is-critical"], data["priority-high"], data["top-priority"],
                // Round 62 Area C (F4):
                // urgentFlag / priorityUrgent /
                // highestPriority /
                // maxPriority /
                // criticalPriority /
                // isEmergency name urgent.
                data["urgentFlag"], data["priorityUrgent"], data["highestPriority"],
                data["maxPriority"], data["criticalPriority"], data["isEmergency"],
                data["urgent_flag"], data["priority_urgent"], data["highest_priority"],
                data["max_priority"], data["critical_priority"], data["is_emergency"],
                data["urgent-flag"], data["priority-urgent"], data["highest-priority"],
                data["max-priority"], data["critical-priority"], data["is-emergency"],
                // Round 63 Area C (F4):
                // urgentPriority /
                // priorityCritical /
                // emergencyFlag /
                // criticalFlag name urgent.
                data["urgentPriority"], data["urgent_priority"], data["urgent-priority"],
                data["priorityCritical"], data["priority_critical"], data["priority-critical"],
                data["emergencyFlag"], data["emergency_flag"], data["emergency-flag"],
                data["criticalFlag"], data["critical_flag"], data["critical-flag"],
                // Round 64 Area C (F3):
                // emergency / isImportant /
                // importantFlag /
                // priorityEmergency name
                // urgent (urgent already).
                // (once already reads.)
                data["emergency"], data["isImportant"], data["is_important"],
                data["is-important"], data["importantFlag"], data["important_flag"],
                data["important-flag"], data["priorityEmergency"], data["priority_emergency"],
                data["priority-emergency"]
            ),
            defaultVal = false
        )

        // Fix 297 (owner order 4 Dec 2026): the "sirf ek martaba"
        // option — show only on the start day, only once.
        val showOnce = parseBooleanFlagAlias(
            listOf(
                data["showOnce"], data["show_once"],
                data["once"], data["showOnceOnly"],
                // Round 58 Area C (F4): kebab
                // show-once twins.
                data["show-once"],
                data["show-once-only"],
                // Round 59 Area C (F4):
                // once_only / singleShow /
                // oneTimeShow and twins.
                data["once_only"], data["once-only"], data["singleShow"],
                data["single_show"], data["single-show"], data["oneTimeShow"],
                data["one_time_show"], data["one-time-show"],
                // Round 60 Area C (F4):
                // singleUse / oneShot /
                // displayOnce / oncePerUser /
                // show_one_time and twins.
                data["singleUse"], data["oneShot"], data["displayOnce"],
                data["oncePerUser"], data["show_one_time"], data["single_use"],
                data["one_shot"], data["display_once"], data["once_per_user"],
                data["showOneTime"], data["single-use"], data["one-shot"],
                data["display-once"], data["once-per-user"], data["show-one-time"],
                // Round 61 Area C (F4):
                // onceOnly / onlyOnce /
                // oneTimeOnly / singleDisplay
                // and twins.
                data["onceOnly"], data["onlyOnce"], data["oneTimeOnly"],
                data["singleDisplay"], data["once_only"], data["only_once"],
                data["one_time_only"], data["single_display"], data["once-only"],
                data["only-once"], data["one-time-only"], data["single-display"],
                // Round 62 Area C (F4):
                // displayOnceOnly /
                // oneDisplay / onlyOneDisplay /
                // onceEver and twins.
                data["displayOnceOnly"], data["oneDisplay"], data["onlyOneDisplay"],
                data["onceEver"], data["display_once_only"], data["one_display"],
                data["only_one_display"], data["once_ever"], data["display-once-only"],
                data["one-display"], data["only-one-display"], data["once-ever"],
                // Round 63 Area C (F4):
                // showOnlyOnce / oneShow /
                // onlyOneShow /
                // displayOneTime /
                // oneTimeDisplay.
                data["showOnlyOnce"], data["show_only_once"], data["show-only-once"],
                data["oneShow"], data["one_show"], data["one-show"],
                data["onlyOneShow"], data["only_one_show"], data["only-one-show"],
                data["displayOneTime"], data["display_one_time"], data["display-one-time"],
                data["oneTimeDisplay"], data["one_time_display"], data["one-time-display"],
                // Round 64 Area C (F3):
                // oneTime / singleTime /
                // showSingleTime /
                // displaySingle.
                data["oneTime"], data["one_time"], data["one-time"],
                data["singleTime"], data["single_time"], data["single-time"],
                data["showSingleTime"], data["show_single_time"], data["show-single-time"],
                data["displaySingle"], data["display_single"], data["display-single"]
            ),
            defaultVal = false
        )

        // Fix 109: the doc's version stamp — written as a server timestamp
        // by toFirestoreMap on every create/edit, and carried by the
        // poller's FCM data as updatedAtMillis. parseTimestampMillis
        // handles Timestamp, millis, seconds and numeric strings.
        val updatedAtMillis = parseTimestampAlias(
            UPDATED_TIMESTAMP_ALIASES.map { data[it] },
            defaultMillis = 0L
        )

        return AnnouncementItem(
            id = id,
            title = title,
            body = body,
            imageUrl = cleanImageUrl,
            buttonText = if (effectiveAction == AnnouncementAction.NONE) null else effectiveButtonText,
            buttonAction = effectiveAction,
            buttonUrl = cleanButtonUrl,
            startAtMillis = startAtMillis,
            endAtMillis = endAtMillis,
            maxShowsPerDay = maxShowsPerDay,
            maxShowsPerWeek = maxShowsPerWeek,
            priority = priority,
            scheduledAtMillis = scheduledAtMillis,
            targetAudience = targetAudience,
            inactiveDaysThreshold = inactiveDaysThreshold,
            isUrgent = isUrgent,
            // Fix 297: carry the "sirf ek martaba" option.
            showOnce = showOnce,
            // Fix R5-S-P3-3 (Round 5): carry the doc's active flag so a
            // paused announcement can be listed (and unpaused) instead of
            // vanishing everywhere.
            active = !isExplicitlyInactive,
            // Fix 109: carry the doc's version stamp (see the field comment).
            updatedAtMillis = updatedAtMillis,
            // Fix 118 (Round 6 S6-P3-1): carry the author's email.
            authorEmail = firstCleanSingleLineString(
                data["authorEmail"], data["author"],
                data["author_email"], data["createdBy"],
                data["created_by"], data["ownerEmail"]
            ).orEmpty().truncateSurrogateSafe(254)
        )
    }

    fun parseFromFcmData(
        messageId: String?,
        notificationTitle: String?,
        notificationBody: String?,
        data: Map<String, String>,
        // Round 19 Area C (P3-3): the FCM sent time, when
        // the caller has it (RemoteMessage.sentTime). It
        // buckets the deterministic no-id seed by day (see
        // below); 0 = unknown, the old content-only seed.
        sentTimeMillis: Long = 0L
    ): AnnouncementItem? {
        // Round 16 Area C (P3-5): a blank announcementId must
        // not shadow a real id alias (or the message id).
        // Round 40 Area C (NEW6): an INVALID primary
        // must not shadow a valid alias either — the
        // first storable alias wins. The FCM
        // messageId is judged separately, after the
        // aliases: it is a transport id, not an
        // announcement alias, and a non-storable one
        // falls through to the deterministic push_
        // mint below instead of rejecting the parse.
        val id = firstStorableAnnouncementId(
            data["announcementId"], data["id"],
            data["announcement_id"], data["docId"],
            data["documentId"], data["announcementID"]
        ) ?: firstStorableAnnouncementId(messageId)
            .orEmpty()
        // Fix 311 (owner 6 Dec 2026): DATA wins over the notification
        // payload — our sender is data-only, and a notification block
        // (e.g. a Firebase console test message) must never override
        // the data's title/body. The notification is only a fallback
        // when the data field is absent or blank.
        // Round 53 Area A (F1): the notification
        // fallback is the LAST alias in the same
        // clean-then-select chain — a controls-only
        // data title/body shadowed both the real
        // data alias and the notification text.
        val title = firstCleanSingleLineString(
            data["title"], data["heading"],
            data["headline"], data["name"],
            data["subject"], notificationTitle
        ).orEmpty()
        val body = firstCleanMultilineString(
            data["body"], data["message"],
            data["description"], data["text"],
            data["content"], data["details"],
            notificationBody
        ).orEmpty()
        if (id.isEmpty() && title.isEmpty() && body.isEmpty()) return null
        // Round 18 Area C (P3-9): a no-id push used to mint
        // push_<now>_<hash> — a NEW identity on every
        // redelivery, so dedup (dispatched guard, history,
        // tombstone) never matched and a retract for it
        // could not either. The id is now a deterministic
        // content hash: the same push redelivered is the
        // same announcement.
        // Round 19 Area C (P3-3): the seed omitted the
        // distinguishing fields — buttonAction, audience,
        // showOnce, urgent, caps, priority, active,
        // updatedAt and every alias form — so two DIFFERENT
        // no-id pushes differing only in those collided into
        // one identity and the second was deduped away. The
        // seed is now the whole data map (sorted, id aliases
        // excluded — blank in this branch by construction),
        // so any field the parser can read distinguishes.
        // The sent-day bucket balances the other side: an
        // identical no-time resend next week is a legitimate
        // new announcement, not a redelivery, and the
        // content-only seed blocked it forever. A redelivery
        // carries the SAME sentTime, so it keeps the same
        // bucket and dedups; a resend on a later day mints a
        // new id. Same-day identical resends still dedup
        // (the caps/showOnce semantics treat them as one).
        // No sentTime (0) keeps the content-only seed —
        // residual: identical resends then still collide.
        val effectiveId = id.ifEmpty {
            val sentDayBucket = if (sentTimeMillis > 0L) {
                (sentTimeMillis / 86_400_000L).toString()
            } else {
                ""
            }
            val seed = buildString {
                append(title).append('\u0000')
                append(body).append('\u0000')
                append(sentDayBucket)
                data.entries
                    .filter { (key, _) ->
                        key !in setOf(
                            "announcementId", "id",
                            "announcement_id", "docId",
                            "documentId", "announcementID"
                        )
                    }
                    .sortedBy { it.key }
                    .forEach { (key, value) ->
                        append('\u0000').append(key)
                            .append('=').append(value)
                    }
            }
            val digest = java.security.MessageDigest
                .getInstance("SHA-256")
                .digest(seed.toByteArray(Charsets.UTF_8))
            "push_" + digest.joinToString("") { "%02x".format(it) }
                .take(32)
        }

        val mergedMap = mutableMapOf<String, Any?>()
        mergedMap.putAll(data)
        mergedMap["title"] = title
        mergedMap["body"] = body
        return parseAnnouncementDocument(
            id = effectiveId,
            data = mergedMap,
            allowInactiveOrExpired = true
        )
    }

    // Round 13 Area C (P3-5): parsed timestamps are clamped
    // to 2020..2100. Extreme values overflowed seconds*1000
    // (a hostile/broken doc wrapped into a negative or
    // far-past window) and unbounded nanoseconds added years.
    // 0/negative stays as-is (unset sentinels: scheduledAt /
    // updatedAt).
    // Round 14 Area C (P3-1): Long.MAX_VALUE is the open-ended
    // sentinel for endAt ONLY. It used to survive clamping
    // for every field, so startAt/scheduledAt = MAX armed an
    // announcement for the heat death of the universe and
    // updatedAt = MAX made every real version look stale
    // against the tombstone/guard compares. Those fields now
    // clamp to 2100 like any other extreme value.
    const val MIN_TIMESTAMP_MILLIS = 1_577_836_800_000L // 2020-01-01 UTC
    const val MAX_TIMESTAMP_MILLIS = 4_102_444_800_000L // 2100-01-01 UTC

    internal fun clampTimestampMillis(
        value: Long,
        preserveOpenEnded: Boolean = false
    ): Long = when {
        value <= 0L -> value
        value == Long.MAX_VALUE && preserveOpenEnded -> value
        else -> value.coerceIn(MIN_TIMESTAMP_MILLIS, MAX_TIMESTAMP_MILLIS)
    }

    // Firestore Timestamp map shape
    // {seconds, nanoseconds} (or the
    // _seconds/_nanoseconds export twins),
    // shared by the Map and JSONObject forms.
    // Bound seconds BEFORE multiplying
    // (overflow) and nanoseconds to a real
    // sub-second part. Null = no usable
    // seconds; the caller takes its default.
    private fun firestoreSecondsMillis(
        secondsRaw: Long?,
        nanosRaw: Long
    ): Long? {
        if (secondsRaw == null || secondsRaw <= 0L) {
            return null
        }
        val seconds = secondsRaw.coerceIn(
            MIN_TIMESTAMP_MILLIS / 1000L,
            MAX_TIMESTAMP_MILLIS / 1000L
        )
        return seconds * 1000L +
            (nanosRaw.coerceIn(0L, 999_999_999L) /
                1_000_000L)
    }

    // Round 49 Area C: a Firestore seconds /
    // nanoseconds value as a STRING
    // ({"seconds":"1767225600"}, the REST /
    // export shape) parses like the numeric
    // twin — Number-only reading took the
    // fail-closed default and a future endsAt
    // reloaded expired. The cheap bounded
    // stamp judge reads it in place (leading
    // zeros past the 64-char string cap
    // included); scan capped, a mega string
    // is no seconds value.
    private fun firestoreSecondsValue(
        raw: Any?
    ): Long? = when (raw) {
        is Number -> raw.toDouble()
            .takeIf { it.isFinite() }?.toLong()
        // Round 50 Area C (F6): the shared
        // stamp bound (see MAX_STAMP_TEXT_CHARS)
        // — a >8,192-zero seconds string parses
        // like the cheap judge reads it.
        is String -> if (
            raw.length <=
            OrderedIdListStore.MAX_STAMP_TEXT_CHARS
        ) {
            OrderedIdListStore
                .parseBoundedStampText(raw)
        } else {
            null
        }
        else -> null
    }

    internal fun parseTimestampMillis(
        raw: Any?,
        defaultMillis: Long,
        preserveOpenEnded: Boolean = false,
        depth: Int = 0
    ): Long {
        if (raw == null) return defaultMillis
        var usedDefault = false
        val parsed = when (raw) {
            is com.google.firebase.Timestamp -> raw.toDate().time
            is java.util.Date -> raw.time
            is Number -> {
                if (!raw.toDouble().isFinite()) {
                    usedDefault = true
                    defaultMillis
                } else {
                    val value = raw.toLong()
                    // Epoch seconds / millis / micros /
                    // nanos by magnitude (F23).
                    // Cluster B fix: the open-ended
                    // Long.MAX_VALUE sentinel must
                    // survive magnitude scaling —
                    // value / 1_000_000 destroyed it
                    // before clampTimestampMillis
                    // could preserve it, so an
                    // absent/explicit-MAX end read
                    // the 2100 cap, never MAX.
                    when {
                        value == Long.MAX_VALUE &&
                            preserveOpenEnded -> value
                        value in 1_000_000_000L..9_999_999_999L ->
                            value * 1000L
                        value in 100_000_000_000_000L..
                            9_999_999_999_999_999L ->
                            value / 1_000L
                        value >= 100_000_000_000_000_000L ->
                            value / 1_000_000L
                        else -> value
                    }
                }
            }
            is Map<*, *> -> {
                val parsedMap = firestoreSecondsMillis(
                    firestoreSecondsValue(raw["seconds"])
                        ?: firestoreSecondsValue(
                            raw["_seconds"]
                        ),
                    firestoreSecondsValue(
                        raw["nanoseconds"]
                    ) ?: firestoreSecondsValue(
                        raw["_nanoseconds"]
                    ) ?: 0L
                )
                // Round 49 Area C: the Firestore
                // REST shape {"timestampValue":
                // "<ISO>"} (or a nested seconds
                // map) parses like the bare value;
                // depth-bounded, sentinel default
                // so a malformed inner value still
                // fails closed to the caller's
                // default.
                val wrapped = if (parsedMap == null &&
                    depth < 2 &&
                    raw.containsKey("timestampValue")
                ) {
                    parseTimestampMillis(
                        raw["timestampValue"],
                        Long.MIN_VALUE,
                        preserveOpenEnded,
                        depth + 1
                    ).takeIf { it != Long.MIN_VALUE }
                } else {
                    null
                }
                if (parsedMap != null) {
                    parsedMap
                } else if (wrapped != null) {
                    wrapped
                } else {
                    usedDefault = true
                    defaultMillis
                }
            }
            // Round 48 Area C: the Firestore-map
            // shape inside stored JSON is a
            // JSONObject, not a Map -- endsAt
            // {"seconds":<future>} reloaded
            // EXPIRED (fail-closed default 0) and
            // startsAt {"seconds":<future>} read
            // start 0, though the same shape as a
            // cloud Map parsed whole. Same
            // seconds/nanoseconds judge.
            is JSONObject -> {
                val parsedObject = firestoreSecondsMillis(
                    firestoreSecondsValue(
                        raw.opt("seconds")
                    ) ?: firestoreSecondsValue(
                        raw.opt("_seconds")
                    ),
                    firestoreSecondsValue(
                        raw.opt("nanoseconds")
                    ) ?: firestoreSecondsValue(
                        raw.opt("_nanoseconds")
                    ) ?: 0L
                )
                val wrapped = if (parsedObject == null &&
                    depth < 2 &&
                    raw.has("timestampValue")
                ) {
                    parseTimestampMillis(
                        raw.opt("timestampValue"),
                        Long.MIN_VALUE,
                        preserveOpenEnded,
                        depth + 1
                    ).takeIf { it != Long.MIN_VALUE }
                } else {
                    null
                }
                if (parsedObject != null) {
                    parsedObject
                } else if (wrapped != null) {
                    wrapped
                } else {
                    usedDefault = true
                    defaultMillis
                }
            }
            is String -> {
                // Round 42 Area C (F23): bound before
                // parse; decimal epoch, signed/leading-
                // zero, micros/nanos and space-separated
                // ISO forms read like their canonical
                // twins.
                if (raw.length > 64) {
                    // Round 49 Area C: past the
                    // 64-char cap the cheap bounded
                    // stamp judge still reads a
                    // numeric stamp whose length is
                    // only leading / fraction zeros
                    // (000...0<millis>,
                    // 0.<zeros><millis>e53) — the
                    // length cap alone took the
                    // default and a future endsAt
                    // reloaded expired, while the
                    // cheap slot judge read the
                    // millis. Scan capped at 8,192;
                    // anything else past the cap
                    // keeps the default.
                    // Round 50 Area C (F6): the
                    // shared stamp bound, not
                    // 8,192 — cheap judge and
                    // parser agree past it.
                    val cheap = if (
                        raw.length <= OrderedIdListStore
                            .MAX_STAMP_TEXT_CHARS
                    ) {
                        OrderedIdListStore
                            .parseBoundedStampText(raw)
                    } else {
                        null
                    } ?: return defaultMillis
                    return clampTimestampMillis(
                        when {
                            cheap == Long.MAX_VALUE &&
                                preserveOpenEnded -> cheap
                            cheap in
                                1_000_000_000L..
                                9_999_999_999L ->
                                cheap * 1000L
                            cheap in
                                100_000_000_000_000L..
                                9_999_999_999_999_999L ->
                                cheap / 1_000L
                            cheap >=
                                100_000_000_000_000_000L ->
                                cheap / 1_000_000L
                            else -> cheap
                        },
                        preserveOpenEnded
                    )
                }
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) return defaultMillis
                // Round 53 Area C (F4): a leading
                // '+' is no stamp on any path
                // (see the stamp judge) — the
                // old removePrefix read a
                // "+<now>" string fresh while
                // the cheap scans read it 0.
                // It falls through to the ISO
                // parse, which refuses it, and
                // takes the default.
                val numericText = trimmed
                val numeric = if (
                    trimmed.startsWith("+") ||
                    trimmed.startsWith("\uFF0B")
                ) {
                    null
                } else {
                    numericText.toLongOrNull()
                        ?: numericText.toDoubleOrNull()
                            ?.takeIf { it.isFinite() }
                            ?.toLong()
                }
                    // Round 50 Area C (F6): a bare
                    // Urdu/Arabic-Indic digit stamp
                    // judges by the shared stamp
                    // parser (ASCII forms above keep
                    // their exact old reading).
                    ?: OrderedIdListStore
                        .parseBoundedStampText(trimmed)
                numeric?.let { value ->
                    return clampTimestampMillis(
                        when {
                            value == Long.MAX_VALUE &&
                                preserveOpenEnded -> value
                            value in 1_000_000_000L..
                                9_999_999_999L ->
                                value * 1000L
                            value in 100_000_000_000_000L..
                                9_999_999_999_999_999L ->
                                value / 1_000L
                            value >=
                                100_000_000_000_000_000L ->
                                value / 1_000_000L
                            else -> value
                        },
                        preserveOpenEnded
                    )
                }
                val isoText = if (trimmed.length > 10 &&
                    trimmed[10] == ' '
                ) {
                    trimmed.replaceRange(10, 11, "T")
                } else trimmed
                val dateParsed = runCatching {
                    Instant.parse(isoText).toEpochMilli()
                }.getOrNull()
                    ?: runCatching {
                        OffsetDateTime.parse(
                            isoText,
                            java.time.format.DateTimeFormatter
                                .ofPattern(
                                    "yyyy-MM-dd'T'HH:mm:ss" +
                                        "[.SSSSSSSSS]Z"
                                )
                        ).toInstant().toEpochMilli()
                    }.getOrNull()
                    ?: runCatching { OffsetDateTime.parse(isoText).toInstant().toEpochMilli() }.getOrNull()
                    ?: runCatching {
                        LocalDateTime.parse(isoText)
                            .atZone(ZoneId.systemDefault())
                            .toInstant()
                            .toEpochMilli()
                    }.getOrNull()
                    ?: runCatching {
                        LocalDate.parse(trimmed)
                            .atStartOfDay(ZoneId.systemDefault())
                            .toInstant()
                            .toEpochMilli()
                    }.getOrNull()
                if (dateParsed == null) usedDefault = true
                dateParsed ?: defaultMillis
            }
            else -> {
                usedDefault = true
                defaultMillis
            }
        }
        // The default itself (0 / the endAt Long.MAX_VALUE
        // sentinel) is never clamped into a real window — but
        // an EXPLICIT Long.MAX_VALUE in a non-end field is a
        // value, not the default, and clamps (P3-1).
        return if (usedDefault || parsed == defaultMillis &&
            !(parsed == Long.MAX_VALUE && !preserveOpenEnded)
        ) {
            parsed
        } else {
            clampTimestampMillis(parsed, preserveOpenEnded)
        }
    }

    // Round 14 Area C (P3-3): bounded numeric parse. A mega
    // Number (1e20, Int.MAX) or numeric string clamps into
    // [minVal, maxVal] instead of saturating/wrapping into
    // the field; a malformed type or non-finite number takes
    // the default. Below-minimum values clamp UP to minVal
    // for caps (a 0/negative cap still shows once, as the
    // old parsePositiveInt defaulting effectively allowed)
    // — except priority, whose range includes negatives.
    // Round 53 Area C (F13): caps judge
    // EXACT-integral, like the manifest
    // numbers — 2.9 / "2.9" floored to a
    // 2/day cap the doc never stated; a
    // fractional cap is malformed and
    // takes the default (or the next
    // alias), never its floor. Integral
    // forms (2, 2.0, "2.0", "2e0") read
    // as before. A string judges streaming
    // with the stamp judge's leading-zero
    // rule — "+000...02" past the old
    // 32-char cap read null/default while
    // its short twin read 2; significant
    // digits stay bounded, a mega integer
    // saturates to MAX/MIN and clamps.
    private fun parseBoundedLongOrNull(raw: Any?): Long? =
        when (raw) {
            is Byte, is Short, is Int, is Long ->
                (raw as Number).toLong()
            is Number -> {
                val d = raw.toDouble()
                if (d.isFinite() && d % 1.0 == 0.0) {
                    d.toLong()
                } else {
                    null
                }
            }
            is String -> exactIntegralLongOrNull(raw)
            else -> null
        }

    private fun exactIntegralLongOrNull(
        raw: String
    ): Long? {
        if (raw.length >
            OrderedIdListStore.MAX_STAMP_TEXT_CHARS
        ) {
            return null
        }
        // Round 57 Area C (F12): No/Nl
        // numerals fold like the volume
        // judge (² / ① / Ⅻ read 2 / 1 /
        // 12) — expanded before the
        // streaming judge, whose peek is
        // one digit wide. Fractions
        // (numeric -2) stay whole and
        // reject, never truncate.
        val clean = buildString(raw.length) {
            var idx = 0
            val trimmed = raw.trim()
            while (idx < trimmed.length) {
                val cp = Character.codePointAt(
                    trimmed, idx
                )
                idx += Character.charCount(cp)
                val type = Character.getType(cp)
                val numeric =
                    Character.getNumericValue(cp)
                if ((type ==
                        Character.OTHER_NUMBER.toInt() ||
                        type ==
                        Character.LETTER_NUMBER
                            .toInt()) && numeric >= 0
                ) {
                    append(numeric.toString())
                } else {
                    appendCodePoint(cp)
                }
            }
        }
        // Round 54 Area C (F12): the cap
        // string folds like the stamp judge
        // — every Nd digit (supplementary
        // included), fullwidth ＋－．ｅＥ and
        // the Arabic decimal ٫ — "۲" / "２"
        // / "2٫0" took the default while
        // their ASCII twins read 2.
        var i = 0
        fun peek(): Char? {
            if (i >= clean.length) return null
            val cp = Character.codePointAt(clean, i)
            return when {
                Character.getType(cp) ==
                    Character.DECIMAL_DIGIT_NUMBER
                        .toInt() ->
                    '0' + Character.digit(cp, 10)
                // Round 55 Area C (F12):
                // ﹢ (U+FE62) plus, ﹒ (U+FE52)
                // dot and the superscript/
                // subscript/small minus signs
                // fold like their ASCII twins
                // — "2e﹢0" / "2﹒0" / "⁻2"
                // took the default.
                // Round 56 Area C (F12):
                // superscript plus ⁺ (U+207A),
                // en/em dash as minus, and
                // halfwidth ｡ (U+FF61) as dot
                // fold like their twins.
                cp == 0xFF0B || cp == 0xFE62 ||
                    cp == 0x207A ||
                    // Round 57 Area C (F12):
                    // subscript plus beside
                    // superscript plus.
                    cp == 0x208A ||
                    // Round 58 Area C (F5):
                    // ➕ (2795) plus.
                    // Round 59 Area C (F5):
                    // ✚ (271A) / ⊕ (2295).
                    cp == 0x2795 ||
                    cp == 0x271A ||
                    cp == 0x2295 ||
                    // Round 60 Area C (F5):
                    // ✜ (271C) / ✛ (271B) /
                    // ⨁ (2A01) plus.
                    cp == 0x271C ||
                    cp == 0x271B ||
                    cp == 0x2A01 ||
                    // Round 61 Area C (F5):
                    // \u2214 / \u2A22 plus.
                    cp == 0x2214 ||
                    cp == 0x2A22 ||
                    // Round 62 Area C (F5):
                    // \u2A23-\u2A28 plus.
                    cp in 0x2A23..0x2A28 -> '+'
                // Round 57 Area C (F12): the
                // WHOLE volume minus family
                // signs here too (2010/11/12/
                // 15, FE58, 2043, and the new
                // 2E3A/2E3B/2E40/2796/00AD).
                cp == 0xFF0D || cp == 0x2212 ||
                    cp == 0x207B || cp == 0x208B ||
                    cp == 0xFE63 || cp == 0x2013 ||
                    cp == 0x2014 || cp == 0x2010 ||
                    cp == 0x2011 || cp == 0x2012 ||
                    cp == 0x2015 || cp == 0xFE58 ||
                    cp == 0x2043 || cp == 0x2E3A ||
                    cp == 0x2E3B || cp == 0x2E40 ||
                    cp == 0x2796 || cp == 0x00AD ||
                    // Round 58 Area C (F5):
                    // ⸗ (2E17) / ⸚ (2E1A).
                    // Round 59 Area C (F5):
                    // ˗ (02D7).
                    cp == 0x2E17 || cp == 0x2E1A ||
                    cp == 0x02D7 ||
                    // Round 60 Area C (F5):
                    // ⊖ (2296) / ∸ (2238) /
                    // ⊝ (229D) minus.
                    cp == 0x2296 ||
                    cp == 0x2238 ||
                    cp == 0x229D ||
                    // Round 61 Area C (F5):
                    // \u2A2A minus.
                    cp == 0x2A2A ||
                    // Round 62 Area C (F5):
                    // \u2A29 minus.
                    cp == 0x2A29 ->
                    '-'
                // Round 57 Area C (F12): the
                // WHOLE volume dot family is
                // a decimal dot here too
                // (2024/3002/00B7/30FB/2027/
                // FF65/2E31/22C5/2219/2E33,
                // and the new 2022/0387/
                // 2E30/2E32).
                cp == 0xFF0E || cp == 0x066B ||
                    cp == 0xFE52 || cp == 0xFF61 ||
                    cp == 0x2024 || cp == 0x3002 ||
                    cp == 0x00B7 || cp == 0x30FB ||
                    cp == 0x2027 || cp == 0xFF65 ||
                    cp == 0x2E31 || cp == 0x22C5 ||
                    cp == 0x2219 || cp == 0x2E33 ||
                    cp == 0x2022 || cp == 0x0387 ||
                    cp == 0x2E30 || cp == 0x2E32 ||
                    // Round 58 Area C (F5):
                    // ∘ (2218) / ᛫ (16EB) /
                    // ‣ (2023) / ⸮ (2E2E).
                    // Round 59 Area C (F5):
                    // ᛬ ᛭ (16EC/D), ⁛ ⁜ ⁞
                    // (205B/C/E), ⸭ (2E2D).
                    cp == 0x2218 || cp == 0x16EB ||
                    cp == 0x2023 || cp == 0x2E2E ||
                    cp == 0x16EC || cp == 0x16ED ||
                    cp == 0x205B || cp == 0x205C ||
                    cp == 0x205E || cp == 0x2E2D ||
                    // Round 60 Area C (F5):
                    // ⁝ (205D) / ⁚ (205A) /
                    // ᛪ (16EA) dot.
                    cp == 0x205D ||
                    cp == 0x205A ||
                    cp == 0x16EA ||
                    // Round 61 Area C (F5):
                    // \u0701 / \u0702 dot.
                    cp == 0x0701 ||
                    cp == 0x0702 ->
                    '.'
                cp == 0xFF45 -> 'e'
                cp == 0xFF25 -> 'E'
                // Round 58 Area C (F5): the
                // exponent letter twins —
                // ₑ (2091) / ᵉ (1D49) /
                // ℯ (212F) / ⅇ (2147) read
                // as e (2ₑ0 is 2, like 2e0).
                cp == 0x2091 || cp == 0x1D49 ||
                    cp == 0x212F || cp == 0x2147 ||
                    // Round 59 Area C (F5):
                    // ᴱ (1D31) / ⒠ (24A0) /
                    // ⓔ (24D4).
                    cp == 0x1D31 || cp == 0x24A0 ||
                    cp == 0x24D4 ||
                    // Round 60 Area C (F5):
                    // ᴇ (1D07) / ℮ (212E).
                    cp == 0x1D07 ||
                    cp == 0x212E ||
                    // Round 61 Area C (F5):
                    // \u24BA exponent.
                    cp == 0x24BA ||
                    // Round 64 Area C (F11):
                    // mathematical small e
                    // forms read as e
                    // (volume/manifest
                    // parity). \u24E0 /
                    // \u1D4A stay NOT e.
                    cp == 0x1D41E ||
                    cp == 0x1D452 ||
                    cp == 0x1D486 ||
                    cp == 0x1D4BA ||
                    cp == 0x1D4EE ||
                    cp == 0x1D522 ||
                    cp == 0x1D556 ||
                    cp == 0x1D58A ||
                    cp == 0x1D5BE ||
                    cp == 0x1D5F2 ||
                    cp == 0x1D626 ||
                    cp == 0x1D65A ||
                    cp == 0x1D68E ->
                    'e'
                cp > 0xFFFF -> '\u0000'
                else -> cp.toChar()
            }
        }
        fun advance() {
            i += Character.charCount(
                Character.codePointAt(clean, i)
            )
        }
        var negative = false
        val sign = peek()
        if (sign == '+' || sign == '-') {
            negative = sign == '-'
            advance()
        }
        // Mantissa digits (integer + fraction)
        // stream: significant count, trailing
        // zeros, first 19 significant digits.
        var sigCount = 0L
        var trailingZeros = 0L
        val head = StringBuilder()
        var headDigits = 0
        var intDigits = 0
        var fracDigits = 0L
        fun mantissaDigit(c: Char) {
            if (sigCount == 0L && c == '0') return
            sigCount++
            if (c == '0') {
                trailingZeros++
            } else {
                trailingZeros = 0L
            }
            if (headDigits < 19) {
                head.append(c)
                headDigits++
            }
        }
        while (true) {
            val c = peek() ?: break
            if (c !in '0'..'9') break
            mantissaDigit(c)
            intDigits++
            advance()
        }
        if (peek() == '.') {
            advance()
            while (true) {
                val c = peek() ?: break
                if (c !in '0'..'9') break
                mantissaDigit(c)
                fracDigits++
                advance()
            }
        }
        if (intDigits == 0 && fracDigits == 0L) {
            return null
        }
        var expValue = 0L
        val expMark = peek()
        if (expMark == 'e' || expMark == 'E') {
            advance()
            var expNegative = false
            val expSign = peek()
            if (expSign == '+' || expSign == '-') {
                expNegative = expSign == '-'
                advance()
            }
            var expDigits = 0
            var exp = 0L
            // Round 54 Area C (F12): the
            // exponent saturates at a bound
            // past anything the mantissa can
            // cancel (its length + 64), never
            // at a fixed 1e6 — a mega
            // exponent over a mega trailing-
            // zero mantissa judged integral
            // at the capped exponent while
            // the true value is fractional.
            // Bounded and exact: past the
            // bound the sign alone decides
            // (saturate / fractional-null).
            val expCap = clean.length + 64L
            while (true) {
                val c = peek() ?: break
                if (c !in '0'..'9') break
                if (exp <= expCap) {
                    exp = minOf(
                        exp * 10 + (c - '0'),
                        expCap + 1
                    )
                }
                expDigits++
                advance()
            }
            if (expDigits == 0) return null
            expValue = if (expNegative) -exp else exp
        }
        if (i != clean.length) return null
        if (sigCount == 0L) return 0L
        // value = mantissa * 10^shift
        val shift = expValue - fracDigits
        if (shift < 0 && trailingZeros < -shift) {
            return null
        }
        val resultDigits = sigCount + shift
        if (resultDigits > 19L) {
            return if (negative) {
                Long.MIN_VALUE
            } else {
                Long.MAX_VALUE
            }
        }
        if (resultDigits <= 0L) return null
        // First resultDigits significant
        // digits: head holds the first 19,
        // drop the surplus tail. A 19-digit
        // head past Long magnitude saturates.
        val headText = head.toString()
        var value = (
            if (resultDigits < headDigits) {
                headText.substring(
                    0, resultDigits.toInt()
                )
            } else {
                headText
            }
            ).toLongOrNull() ?: return if (negative) {
            Long.MIN_VALUE
        } else {
            Long.MAX_VALUE
        }
        var pad = resultDigits - headDigits
        while (pad > 0L) {
            if (value > Long.MAX_VALUE / 10L) {
                return if (negative) {
                    Long.MIN_VALUE
                } else {
                    Long.MAX_VALUE
                }
            }
            value *= 10L
            pad--
        }
        if (!negative) return value
        return if (value == Long.MIN_VALUE) {
            Long.MIN_VALUE
        } else {
            -value
        }
    }

    internal fun parseBoundedInt(
        raw: Any?,
        minVal: Int,
        maxVal: Int,
        defaultVal: Int
    ): Int {
        val parsed = parseBoundedLongOrNull(raw)
            ?: return defaultVal.coerceIn(minVal, maxVal)
        return parsed.coerceIn(minVal.toLong(), maxVal.toLong()).toInt()
    }

    // Round 16 Area C (P3-5): first PARSEABLE alias wins — a
    // blank/malformed primary cap no longer shadows the real
    // value in its alias (the default silently replaced it).
    internal fun parseBoundedIntAlias(
        values: List<Any?>,
        minVal: Int,
        maxVal: Int,
        defaultVal: Int
    ): Int {
        val parsed = values.firstNotNullOfOrNull { parseBoundedLongOrNull(it) }
            ?: return defaultVal.coerceIn(minVal, maxVal)
        return parsed.coerceIn(minVal.toLong(), maxVal.toLong()).toInt()
    }

    // Round 16 Area C (P3-5): first alias carrying a real
    // timestamp wins. Blank/invalid/zero (unset) primaries
    // shadowed valid aliases — a future announcement with
    // scheduledAt="" + scheduledAtMillis=<future> parsed as
    // due now. An explicit zero with NO valid alias keeps
    // its old meaning (the first present candidate parses
    // with the real default).
    // Round 29 Area C (P3): [failClosedWhenPresent] (the
    // end field only) breaks that last rule on purpose:
    // an explicit endAt/endAtMillis of 0/negative (or a
    // malformed present value) with no valid alias is
    // EXPIRED (0), never the open-ended default — a
    // malformed end used to stay eligible forever. An
    // absent end still takes the open-ended default, and
    // a valid alias beside a malformed primary still
    // wins. Start/scheduled keep the old meaning: an
    // explicit 0 there is "due now", the same as absent,
    // and a future scheduledAt still gates via maxOf.
    internal fun parseTimestampAlias(
        values: List<Any?>,
        defaultMillis: Long,
        preserveOpenEnded: Boolean = false,
        failClosedWhenPresent: Boolean = false
    ): Long {
        val present = values.filter { raw ->
            raw != null && !(raw is String && raw.isBlank())
        }
        for (raw in present) {
            val parsed = parseTimestampMillis(
                raw,
                defaultMillis = Long.MIN_VALUE,
                preserveOpenEnded = preserveOpenEnded
            )
            if (parsed != Long.MIN_VALUE && parsed > 0L) return parsed
        }
        if (present.isEmpty()) return defaultMillis
        if (failClosedWhenPresent) return 0L
        return parseTimestampMillis(
            present.first(), defaultMillis, preserveOpenEnded
        )
    }

    // Round 14 Area C (P3-3): strict boolean — urgent bypasses
    // the caps, so isUrgent=2 / "maybe" must not read as true.
    // Only recognised true forms are true; malformed takes
    // the (false) default.
    // Round 16 Area C (P3-5): first RECOGNISED boolean alias
    // wins — isUrgent="" beside urgent=true read as not
    // urgent. An explicit false is recognised and still
    // shadows a later true, exactly as before.
    internal fun parseBooleanFlagAlias(
        values: List<Any?>,
        defaultVal: Boolean
    ): Boolean {
        for (raw in values) {
            when (raw) {
                is Boolean -> return raw
                is Number -> when (raw.toDouble()) {
                    1.0 -> return true
                    0.0 -> return false
                    else -> Unit // malformed: try the alias
                }
                is String -> when (raw.trim().lowercase(Locale.US)) {
                    "true", "1", "yes", "on", "enabled",
                    // Round 59 Area C (F4):
                    // y / t read true for
                    // urgent / showOnce.
                    "active", "y", "t" -> return true
                    "false", "0", "no", "off", "disabled",
                    "inactive", "paused", "n", "f" ->
                        return false
                    else -> Unit // blank/malformed: try the alias
                }
                else -> Unit
            }
        }
        return defaultVal
    }
}

/**
 * Persistent local store for scheduled announcements created on-device or received via FCM ahead
 * of their scheduledAt time, ensuring scheduled announcements survive app restarts and fire their
 * notification + Home popup right at scheduledAt.
 */
object AnnouncementScheduleStore {
    private const val PREFS_NAME = "one_crore_scheduled_announcements_prefs"
    private const val KEY_ITEMS = "scheduled_announcement_items"
    private const val KEY_DISPATCHED_PUSH_IDS = "dispatched_push_announcement_ids"
    // Fix R5-A-P3-2 (Round 5): ids whose owner delete failed (offline /
    // timed out) — the retry loop replays the tombstone write for these,
    // so a failed delete is not silently forgotten.
    private const val KEY_PENDING_DELETE_IDS = "pending_delete_announcement_ids"
    // R3-P2-44: the store is a SharedPreferences JSON array — bound it, or every
    // announcement ever received lives here forever.
    private const val MAX_STORED_ANNOUNCEMENTS = 50
    // Round 3 Area C: pending-delete ids are bounded — the set
    // grew forever when deletes kept failing offline. Oldest
    // entries drop first; the newest delete always lands.
    internal const val MAX_PENDING_DELETES = 100
    // Round 7 Area C (P2): whose announcements these are. The store
    // was account-blind — items received under account A kept
    // dispatching after sign-out (audience/history resolved to the
    // fallback user) and after an account switch (posted to B,
    // counted against B's caps/history). KEY_STORE_OWNER_USER_ID
    // stamps the account the dispatchable copies belong to;
    // KEY_PENDING_OWNER_USER_ID stamps the account that owns the
    // preserved pending work (unpublished edits + queued deletes)
    // across a sign-out/switch clear, so only that account can
    // dispatch or publish it when it returns.
    private const val KEY_STORE_OWNER_USER_ID = "scheduled_store_owner_user_id"
    private const val KEY_PENDING_OWNER_USER_ID = "scheduled_pending_owner_user_id"
    // Round 8 Area C (P2): per-id owner of each queued pending
    // delete (JSON object id -> uid), the delete twin of the
    // per-item pendingOwnerUserId. The single pending-owner stamp
    // above survives only as the legacy fallback for work queued
    // before the per-item stamps existed.
    private const val KEY_PENDING_DELETE_OWNERS = "pending_delete_owner_user_ids"
    // Round 38 Area C (NEW-1): the dispatched guard is
    // bounded by COUNT, not by liveness. The old prune
    // kept only entries whose id was still in the store,
    // so the guard a pause/delete had just re-marked
    // (Fix 128) was deleted by the next unrelated save
    // and a redelivered pre-pause push re-posted the
    // retracted announcement. Live entries always stay;
    // non-live (retracted/dispatched) entries stay too,
    // newest-version first, up to this total. Only the
    // sign-out clear still prunes live-only (the next
    // account starts clean; its copies re-sync).
    internal const val MAX_DISPATCHED_GUARD_ENTRIES = 200
    // Round 38 Area C (NEW-7): a present-but-corrupt
    // owner stamp is NOT an absent stamp. Reading it as
    // null made stampStoreOwner stamp the current
    // account over it and adopt the previous account's
    // unstamped pending items/deletes, and made every
    // pendingOwnerOf partition treat that work as the
    // current account's. The corrupt raw is preserved
    // aside and the stamp reads as this sentinel, which
    // no real uid equals: adoption, dispatch and replay
    // of unstamped work all fail closed, while work
    // carrying its own per-item stamp is unaffected.
    // The sentinel is never stamped onto an ITEM or a
    // delete owner; Round 39 (F2) writes it as the
    // pending-owner stamp itself when unstamped work's
    // owner is unprovable (corrupt store stamp), so the
    // partition survives the store stamp's removal.
    internal const val CORRUPT_OWNER_STAMP =
        "\u0000corrupt-owner-stamp"

    // Round 38 Area C (NEW-7): preserving owner-stamp
    // read (see CORRUPT_OWNER_STAMP). A genuine String
    // (or a one-element set holding one, the preserving
    // recovery) of uid length reads back; blank reads
    // absent (legacy); anything else present is corrupt
    // — preserved aside, sentinel returned.
    private fun readOwnerStamp(
        prefs: SharedPreferences,
        key: String
    ): String? {
        val raw = runCatching { prefs.all[key] }
            .getOrNull() ?: return null
        val recovered = when (raw) {
            is String -> raw
            is Set<*> -> raw.singleOrNull() as? String
            else -> null
        }
        if (recovered == null ||
            recovered.length > 512
        ) {
            prefs.preserveCorruptRaw(key, raw)
            return CORRUPT_OWNER_STAMP
        }
        return recovered.takeIf { it.isNotBlank() }
    }

    // Round 38 Area C (NEW-7): preserving dispatched-
    // guard read. A corrupt-typed value (a bare String,
    // an Int) read as empty and the next mark overwrote
    // the slot, destroying the only copy of the guard.
    // The raw is preserved aside first (the milestone
    // set pattern); a bare String is never recovered as
    // an entry (Round 31: "broken" is not an id).
    // Entries past the 4096 entry bound (an escaped
    // 1500-char id plus ":version" always fits) drop
    // with the raw preserved, never truncated.
    private fun readDispatchedIds(
        prefs: SharedPreferences
    ): Set<String> {
        val raw = runCatching {
            prefs.all[KEY_DISPATCHED_PUSH_IDS]
        }.getOrNull() ?: return emptySet()
        if (raw !is Set<*>) {
            prefs.preserveCorruptRaw(
                KEY_DISPATCHED_PUSH_IDS, raw
            )
            return emptySet()
        }
        // Round 42 Area C (F13/F24): canonicalise
        // before cap/dedupe (id:00123 meets id:123),
        // scan a bounded window of a corrupt set.
        val kept = raw.asSequence()
            .filterIsInstance<String>()
            .take(MAX_DISPATCHED_GUARD_ENTRIES * 8 + 64)
            .mapNotNull {
                canonicalVersionedAnnouncementEntry(it)
            }.toSet()
        if (kept.size != raw.size) {
            prefs.preserveCorruptRaw(
                KEY_DISPATCHED_PUSH_IDS, raw
            )
        }
        return kept
    }

    // Round 38 Area C (NEW-1): the bounded guard prune
    // (see MAX_DISPATCHED_GUARD_ENTRIES). Live entries
    // are never evicted; the remaining slots fill with
    // the newest-version non-live entries (a retracted
    // id's guard survives unrelated saves), ties broken
    // by entry text so the result is deterministic.
    // [protectedEntry] (the entry a mark just wrote)
    // counts as live for this prune.
    internal fun pruneDispatchedEntries(
        current: Set<String>,
        liveIds: Set<String>,
        protectedEntry: String? = null,
        maxEntries: Int = MAX_DISPATCHED_GUARD_ENTRIES
    ): Set<String> {
        // Round 41 Area C (NEW6): corrupt entries
        // leave before the cap judges — a huge-
        // version corrupt entry sorted newest and
        // evicted a real guard. The just-marked
        // protected entry always stands.
        val valid = current.asSequence()
            .take(maxEntries.coerceAtLeast(0) * 8 + 64)
            .mapNotNull { entry ->
                if (entry == protectedEntry) entry
                else canonicalVersionedAnnouncementEntry(entry)
            }.toSet()
        if (valid.size <= maxEntries) return valid
        val live = valid.filter {
            it == protectedEntry ||
                canonicalGuardId(dispatchedEntryId(it)) in liveIds
        }
        val slots = (maxEntries - live.size)
            .coerceAtLeast(0)
        val newestNonLive = (valid - live.toSet())
            .sortedWith(
                compareByDescending<String> {
                    dispatchedEntryVersion(it)
                }.thenByDescending { it }
            ).take(slots)
        return (live + newestNonLive).toSet()
    }

    // Round 36 Area C (C6): present-but-corrupt is not
    // absent. Before any overwrite of the items slot,
    // a corrupt raw (wrong type, unparseable JSON) is
    // preserved aside — the old read-empty-then-write
    // destroyed the only copy of the schedule (pending
    // unpublished work included) on the next save.
    private fun preserveCorruptItemsRaw(prefs: SharedPreferences) {
        val raw = runCatching { prefs.all[KEY_ITEMS] }
            .getOrNull() ?: return
        val corrupt = when (raw) {
            is String -> raw.isNotBlank() && (
                raw.length > 4_000_000 || try {
                    JSONArray(raw)
                    false
                } catch (_: Exception) {
                    true
                } catch (_: StackOverflowError) {
                    true
                }
            )
            else -> true
        }
        if (corrupt) prefs.preserveCorruptRaw(KEY_ITEMS, raw)
    }

    private fun putItems(
        editor: SharedPreferences.Editor,
        prefs: SharedPreferences,
        items: List<AnnouncementItem>
    ) {
        preserveCorruptItemsRaw(prefs)
        val arr = JSONArray()
        items.forEach { arr.put(it.toJsonObject()) }
        editor.putString(KEY_ITEMS, arr.toString())
    }

    private fun writeItems(prefs: SharedPreferences, items: List<AnnouncementItem>) {
        val editor = prefs.edit()
        putItems(editor, prefs, items)
        editor.apply()
    }

    private fun pruneDispatchedIds(
        prefs: SharedPreferences,
        liveIds: Set<String>,
        // Round 38 Area C (NEW-1): only the sign-out
        // clear prunes live-only; every save/expire
        // prune keeps the newest retracted guards.
        liveOnly: Boolean = false
    ) {
        val current = readDispatchedIds(prefs)
        // Fix 119 (Round 7 A-P2-1): entries are versioned "id:version" —
        // compare the id part, not the whole entry.
        val kept = if (liveOnly) {
            current.filter {
                canonicalGuardId(dispatchedEntryId(it)) in liveIds
            }.toSet()
        } else {
            pruneDispatchedEntries(current, liveIds)
        }
        if (kept != current) {
            prefs.edit().putStringSet(KEY_DISPATCHED_PUSH_IDS, kept).apply()
        }
    }

    // Round 8 Area C (P2): pending-delete owner map (see
    // KEY_PENDING_DELETE_OWNERS). Callers hold AnnouncementStoreLock.
    private fun readPendingDeleteOwners(prefs: SharedPreferences): MutableMap<String, String> {
        // Round 36 Area C (C6): absent vs present-corrupt
        // distinguished — a corrupt owners map read as
        // empty and the next write overwrote it whole.
        // Preserve the raw aside; cap the read at the
        // pending-delete bound (newest entries win) and
        // bound id/uid lengths, like OrderedIdListStore.
        val rawValue = runCatching {
            prefs.all[KEY_PENDING_DELETE_OWNERS]
        }.getOrNull() ?: return mutableMapOf()
        val raw = rawValue as? String
        if (raw == null) {
            prefs.preserveCorruptRaw(
                KEY_PENDING_DELETE_OWNERS, rawValue
            )
            return mutableMapOf()
        }
        if (raw.isBlank()) return mutableMapOf()
        if (raw.length > 200_000) {
            prefs.preserveCorruptRaw(
                KEY_PENDING_DELETE_OWNERS, raw
            )
            return mutableMapOf()
        }
        return try {
            val obj = JSONObject(raw)
            val entries = buildList {
                obj.keys().forEach { id ->
                    val uid = obj.opt(id) as? String
                    if (OrderedIdListStore
                            .isStorableAnnouncementId(id) &&
                        !uid.isNullOrBlank() && uid.length <= 512
                    ) {
                        add(id to uid)
                    }
                }
            }
            entries.takeLast(MAX_PENDING_DELETES)
                .toMap().toMutableMap()
        } catch (_: Exception) {
            prefs.preserveCorruptRaw(
                KEY_PENDING_DELETE_OWNERS, raw
            )
            mutableMapOf()
        }
    }

    private fun writePendingDeleteOwners(
        editor: SharedPreferences.Editor,
        owners: Map<String, String>,
        prefs: SharedPreferences? = null
    ) {
        // Round 36 Area C (C6): preserve a corrupt raw
        // before this overwrite (readers already do;
        // this covers a write that never read first).
        if (prefs != null) {
            val rawValue = runCatching {
                prefs.all[KEY_PENDING_DELETE_OWNERS]
            }.getOrNull()
            val corrupt = when (rawValue) {
                null -> false
                is String -> rawValue.isNotBlank() && (
                    rawValue.length > 200_000 || try {
                        JSONObject(rawValue)
                        false
                    } catch (_: Exception) {
                        true
                    } catch (_: StackOverflowError) {
                        true
                    }
                )
                else -> true
            }
            if (corrupt) {
                prefs.preserveCorruptRaw(
                    KEY_PENDING_DELETE_OWNERS, rawValue
                )
            }
        }
        val obj = JSONObject()
        owners.entries.asSequence()
            .take(MAX_PENDING_DELETES * 8 + 64)
            .filter {
                OrderedIdListStore
                    .isStorableAnnouncementId(it.key) &&
                    it.value.isNotBlank() &&
                    it.value.length <= 512
            }
            .toList().takeLast(MAX_PENDING_DELETES)
            .forEach { (id, uid) -> obj.put(id, uid) }
        editor.putString(KEY_PENDING_DELETE_OWNERS, obj.toString())
    }

    /** Owner uid per queued pending delete id (stamped entries only). */
    fun getPendingDeleteOwners(context: Context): Map<String, String> =
        AnnouncementStoreLock.withLock {
            readPendingDeleteOwners(
                context.applicationContext
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            )
        }

    // Fix R5-A-P3-2 (Round 5): pending owner deletes, replayed by the
    // retry loop. A success removes the id; a failure leaves it for the
    // next retry.
    fun addPendingDelete(
        context: Context,
        announcementId: String,
        ownerUserId: String? = null
    ) {
        AnnouncementStoreLock.withLock {
        // Round 37 Area C (F4): an id past the uniform
        // bound names no real doc — queueing its delete
        // would replay an invalid Firestore id forever.
        if (!OrderedIdListStore
                .isStorableAnnouncementId(announcementId)
        ) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Round 4 Area C (P3): ordered storage — eviction drops
        // the oldest pending delete, never an arbitrary one.
        OrderedIdListStore.addBounded(
            prefs, KEY_PENDING_DELETE_IDS, announcementId,
            MAX_PENDING_DELETES,
            plainAnnouncementIds = true
        )
        // Round 8 Area C (P2): stamp WHO queued this delete — the
        // caller's uid, else the store owner, else the legacy
        // pending owner. Without it the replay partition cannot
        // tell A's queued delete from B's.
        // Round 38 Area C (NEW-7): a corrupt stamp
        // names nobody — the delete stays unstamped
        // (the corrupt pending stamp then blocks its
        // replay partition), never stamped with the
        // sentinel or adopted by a guessed owner.
        val owner = ownerUserId?.takeIf { it.isNotBlank() }
            ?: readOwnerStamp(prefs, KEY_STORE_OWNER_USER_ID)
                ?.takeIf { it != CORRUPT_OWNER_STAMP }
            ?: readOwnerStamp(prefs, KEY_PENDING_OWNER_USER_ID)
                ?.takeIf { it != CORRUPT_OWNER_STAMP }
        val liveIds = OrderedIdListStore.read(
            prefs, KEY_PENDING_DELETE_IDS, MAX_PENDING_DELETES,
            plainAnnouncementIds = true
        ).toSet()
        val owners = readPendingDeleteOwners(prefs)
            .filterKeys { it in liveIds }.toMutableMap()
        if (owner != null && announcementId in liveIds) {
            owners[announcementId] = owner
        }
        val editor = prefs.edit()
        writePendingDeleteOwners(editor, owners, prefs)
        editor.apply()
        }
    }

    fun removePendingDelete(context: Context, announcementId: String) {
        AnnouncementStoreLock.withLock {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val current = OrderedIdListStore.read(
            prefs, KEY_PENDING_DELETE_IDS, MAX_PENDING_DELETES,
            plainAnnouncementIds = true
        )
        val owners = readPendingDeleteOwners(prefs)
        if (announcementId in current || announcementId in owners) {
            val editor = prefs.edit()
            OrderedIdListStore.write(
                editor, KEY_PENDING_DELETE_IDS,
                current - announcementId, MAX_PENDING_DELETES,
                plainAnnouncementIds = true
            )
            writePendingDeleteOwners(editor, owners - announcementId, prefs)
            editor.apply()
        }
        }
    }

    /** Pending deletes oldest-first (replay order). */
    fun getPendingDeletes(context: Context): Set<String> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return LinkedHashSet(OrderedIdListStore.read(
            prefs, KEY_PENDING_DELETE_IDS, MAX_PENDING_DELETES,
            plainAnnouncementIds = true
        ))
    }

    /**
     * Round 5 Area C (P1): pending cloud work = unpublished /
     * re-push-awaiting items PLUS queued pending deletes, counted
     * by distinct id (an id with both a pending edit and a queued
     * delete is one announcement with pending work, not two). The
     * Settings indicator used the item count alone, so a queued
     * delete was invisible.
     */
    fun pendingWorkCount(
        items: List<AnnouncementItem>,
        pendingDeleteIds: Set<String>
    ): Int {
        val pendingItemIds = items
            .filter { !it.cloudPublished || it.needsRepush }
            .map { it.id }
            .toSet()
        return (pendingItemIds + pendingDeleteIds).size
    }

    fun saveAnnouncement(
        context: Context,
        item: AnnouncementItem,
        // Fix R5-S-P3-1 (Round 5): a push-received copy must not overwrite
        // a pending local edit of the same announcement — the edit would
        // silently never reach the cloud. The two push call sites pass
        // true; the owner's own local saves pass nothing.
        preservePendingLocalEdit: Boolean = false
    ) {
        AnnouncementStoreLock.withLock {
        // Round 37 Area C (F4): never store what the
        // parser would reject on reload / a tombstone
        // cannot hold (see OrderedIdListStore bounds).
        if (!OrderedIdListStore
                .isStorableAnnouncementId(item.id)
        ) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val nowMillis = System.currentTimeMillis()
        if (preservePendingLocalEdit) {
            val existing = getAllAnnouncements(context).firstOrNull { it.id == item.id }
            if (existing != null && (!existing.cloudPublished || existing.needsRepush) &&
                item.cloudPublished && !item.needsRepush
            ) {
                return
            }
            // Round 9 Area C (P3-6): version compare — a stale
            // cloud/push copy (older version, different content)
            // must not overwrite a newer stored copy. Repeated
            // armFuture/sync saves of an out-of-date fetch used
            // to roll the stored copy back with no compare at
            // all. Same content at an older version still saves
            // (the provisional local publish stamp is replaced
            // by the real server version); an unstamped incoming
            // copy (version 0) keeps the old behaviour.
            if (existing != null && !existing.isPendingWork &&
                item.updatedAtMillis > 0L &&
                item.updatedAtMillis < existing.updatedAtMillis &&
                !sameAnnouncementContent(existing, item)
            ) {
                return
            }
        }
        // Round 8 Area C (P2): an unstamped pending item saved
        // under a known store owner adopts that owner — pending
        // work must never sit ownerless, or the next account
        // inherits it. Guarded by the legacy stamp: when another
        // account's pending work is preserved (legacy stamp names
        // them), an unstamped item is THEIRS, not the current
        // store owner's, and stays for the sign-out stamp to
        // attribute. A published copy drops any stale owner.
        val storeOwner = readOwnerStamp(
            prefs, KEY_STORE_OWNER_USER_ID
        )
        val legacyPendingOwner = readOwnerStamp(
            prefs, KEY_PENDING_OWNER_USER_ID
        )
        val effectiveItem = when {
            !item.isPendingWork ->
                if (item.pendingOwnerUserId.isBlank()) item
                else item.copy(pendingOwnerUserId = "")
            item.pendingOwnerUserId.isNotBlank() -> item
            // Round 38 Area C (NEW-7): a corrupt stamp
            // adopts nothing — the sentinel is not an
            // owner an unstamped item can take, and a
            // corrupt pending stamp (sentinel, unequal
            // to any store owner) blocks the adoption.
            storeOwner != null &&
                storeOwner != CORRUPT_OWNER_STAMP &&
                (legacyPendingOwner == null || legacyPendingOwner == storeOwner) ->
                item.copy(pendingOwnerUserId = storeOwner)
            else -> item
        }
        // Round 9 Area C (P3-6): an identical re-save is a
        // no-op. armFuture/sync re-save the same future items
        // on every refresh, and each save re-ran the cap +
        // dispatched prune — repeated saves churned evictions
        // of OTHER items for no change at all.
        if (getAllAnnouncements(context).firstOrNull { it.id == effectiveItem.id } ==
            effectiveItem
        ) {
            return
        }
        val candidates = (getAllAnnouncements(context).filterNot { it.id == effectiveItem.id }
            // Drop items whose window already ended — they can never show again.
            // Fix 183 (Lane D audit): EXCEPT items that still owe the cloud
            // a write (!cloudPublished, or an offline edit awaiting re-push).
            // Fix 166 keeps those for a late publish + the missed-window
            // record — dropping them here deleted a window-passed
            // unpublished item on the very next save (e.g. an FCM receipt
            // save) before the retry loop ever ran. Expired + fully
            // published items still drop, and a kept item can never fire
            // locally: the dispatcher filters on the window, and no alarm
            // is armed for it.
            .filter { it.endAtMillis >= nowMillis || !it.cloudPublished || it.needsRepush } + effectiveItem)
        // Round 2 Area C: cap eviction must never drop a pending item
        // (!cloudPublished / needsRepush — it still owes the cloud a
        // write). The plain take(50) by start date evicted the oldest
        // pending edit when 50 newer items arrived, silently losing it.
        val updated = capStoredAnnouncements(candidates, MAX_STORED_ANNOUNCEMENTS)
        writeItems(prefs, updated)
        pruneDispatchedIds(prefs, updated.map { it.id }.toSet())
        }
    }

    // Round 4 Area C (P1): publish/retry snapshot guard. The cloud
    // write takes seconds; in that window the owner can edit, pause
    // or delete the same announcement locally. Saving the write's
    // snapshot afterwards overwrote that concurrent edit/pause and
    // resurrected a deleted item. [baseline] is the stored copy as
    // it was when the write started (null = not stored yet, a fresh
    // create); the outcome is applied only when the stored copy is
    // still exactly that baseline. On a mismatch the CURRENT stored
    // copy is preserved untouched and returned (null when it was
    // deleted meanwhile) so the caller can leave its alarm/flags
    // to the concurrent change's own path.
    fun saveAnnouncementIfStoreUnchanged(
        context: Context,
        baseline: AnnouncementItem?,
        updated: AnnouncementItem
    ): AnnouncementItem? = AnnouncementStoreLock.withLock {
        val current = getAnnouncementById(context, updated.id)
        if (current != baseline) {
            current
        } else {
            saveAnnouncement(context, updated)
            updated
        }
    }

    /** Remove only when the stored copy is still [snapshot] (see above). */
    fun removeAnnouncementIfStoreUnchanged(
        context: Context,
        snapshot: AnnouncementItem
    ): Boolean = AnnouncementStoreLock.withLock {
        if (getAnnouncementById(context, snapshot.id) != snapshot) {
            false
        } else {
            removeAnnouncement(context, snapshot.id, snapshot.updatedAtMillis)
            true
        }
    }

    // Round 9 Area C (P3-6): content equality ignoring the
    // version stamp and the local-only pending flags/owner —
    // see the stale-version guard in saveAnnouncement.
    internal fun sameAnnouncementContent(
        a: AnnouncementItem,
        b: AnnouncementItem
    ): Boolean = a.copy(
        updatedAtMillis = 0L, cloudPublished = true,
        needsRepush = false, pendingOwnerUserId = ""
    ) == b.copy(
        updatedAtMillis = 0L, cloudPublished = true,
        needsRepush = false, pendingOwnerUserId = ""
    )

    // Round 2 Area C: pending items are exempt from cap eviction —
    // they still owe the cloud a write, so dropping one loses an
    // unpublished announcement / offline edit for good. All pending
    // items stay (even past the cap); the remaining slots fill with
    // the newest non-pending items.
    // Round 9 Area C (P3-6): "newest" meant latest START, so
    // far-future items outranked due-now ones — repeated
    // armFuture saves evicted the announcement that was due
    // today to keep one starting next month. Slots now fill
    // due-first (newest start among due), then future
    // soonest-first, then expired.
    internal fun capStoredAnnouncements(
        items: List<AnnouncementItem>,
        maxItems: Int,
        nowMillis: Long = System.currentTimeMillis()
    ): List<AnnouncementItem> {
        // Round 43 Area C: no arbitrary head cap —
        // take(500) before the pending exemption
        // dropped a pending item sitting past 500
        // despite "pending never evicted". The list
        // is already materialised by the caller
        // (getAll parses a bounded candidate set);
        // pending/newest priority decides the cap.
        val sorted = items
            .sortedByDescending { it.effectiveStartAtMillis }
        if (sorted.size <= maxItems) return sorted
        val pending = sorted.filter { !it.cloudPublished || it.needsRepush }
        val slotsForRest = (maxItems - pending.size).coerceAtLeast(0)
        val rest = sorted.filter { it.cloudPublished && !it.needsRepush }
        val due = rest.filter {
            nowMillis in it.effectiveStartAtMillis..it.endAtMillis
        }
        val future = rest.filter { it.effectiveStartAtMillis > nowMillis }
            .sortedBy { it.effectiveStartAtMillis }
        val expired = rest.filter { it.endAtMillis < nowMillis }
        val keptRest = (due + future + expired).take(slotsForRest)
        return (pending + keptRest).sortedByDescending { it.effectiveStartAtMillis }
    }

    /** Deletes announcements whose window already ended — except items
     * that still owe the cloud a write. Returns how many were removed.
     * Fix 183 (Lane D audit): the old filter deleted EVERY expired item,
     * including offline-created announcements that were never published.
     * reschedulePendingAnnouncements calls this on every app start (and
     * OneCroreApp/BootReceiver call it before the retry loop), so a
     * scheduled announcement whose window passed while the phone was
     * offline was deleted from the store before
     * retryPendingAnnouncementCloudWrites ever saw it — Fix 166's late
     * publish + missed-window record could never fire on the normal
     * path. Pending items are kept until the retry publishes them late
     * (the poller skips expired docs, so no late push goes out; the
     * dispatcher window check means a kept item can never fire
     * locally); the next prune after a successful publish drops them. */
    fun deleteExpiredAnnouncements(context: Context, nowMillis: Long = System.currentTimeMillis()): Int {
        AnnouncementStoreLock.withLock {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val all = getAllAnnouncements(context)
        val kept = all.filter { it.endAtMillis >= nowMillis || !it.cloudPublished || it.needsRepush }
        if (kept.size == all.size) return 0
        writeItems(prefs, kept)
        pruneDispatchedIds(prefs, kept.map { it.id }.toSet())
        return all.size - kept.size
        }
    }

    fun getAllAnnouncements(context: Context): List<AnnouncementItem> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Round 31 Area C (P3-4): getString throws
        // ClassCastException on a corrupt-typed value,
        // outside the parse try below — one corrupt
        // store aborted every reader (incl. the pre-26
        // tray sweep). Corrupt reads as empty.
        // Round 36 Area C (C6): absent vs present-corrupt
        // distinguished and the corrupt raw preserved
        // aside (see preserveCorruptItemsRaw), and the
        // read itself is capped + deduped like the
        // write — an oversized/duplicated stored list
        // returned whole and re-serialized on every
        // read-modify-write. Newest copy of a duplicated
        // id wins.
        // Round 37 Area C (F1): the read cap is the
        // WRITE cap exactly, pending exemption included
        // — capStoredAnnouncements already returns every
        // pending item plus the capped rest. The extra
        // take(50) here silently dropped pending items
        // past 50 on READ, and the next read-modify-
        // write persisted that capped list, losing the
        // unpublished work forever. (The parse above
        // already materialises the whole stored list,
        // so returning all pending adds no new cost.)
        val rawValue = runCatching { prefs.all[KEY_ITEMS] }
            .getOrNull() ?: return emptyList()
        val raw = rawValue as? String
        if (raw == null) {
            prefs.preserveCorruptRaw(KEY_ITEMS, rawValue)
            return emptyList()
        }
        if (raw.isBlank()) return emptyList()
        if (raw.length > 4_000_000) {
            prefs.preserveCorruptRaw(KEY_ITEMS, raw)
            return emptyList()
        }
        val parsed: List<AnnouncementItem> = try {
            val arr = JSONArray(raw)
            if (arr.length() > 500) {
                prefs.preserveCorruptRaw(KEY_ITEMS, raw)
            }
            // Round 43 Area C: PRIORITY candidate
            // scan — the first 500 array entries
            // parsed whole and a pending/newest item
            // past them never read (then the next
            // read-modify-write persisted its loss).
            // Cheap field reads over a bounded
            // window pick the candidates: pending
            // first (malformed flags read pending,
            // like fromJsonObject), then newest
            // effective start; newest copy per id.
            // Round 44 Area C (F1): the cheap
            // validity gate runs BEFORE a candidate
            // slot is taken and stamps rank bounded,
            // so invalid/mega-stamped pending entries
            // cannot crowd out the valid pending
            // entry behind them; parsing then runs
            // until 500 VALID distinct ids, falling
            // back to an older copy when the newest
            // copy of an id refuses the full parse.
            // Round 45 Area C: no head examined bound
            // — min(length, 5_000) never read a valid
            // pending entry at index 5_000 behind
            // 5_000 invalid ones (raw under the 4M
            // cap) and the next write persisted its
            // loss. The JSONArray is already
            // materialised whole under the raw-length
            // cap, so the bound protected nothing:
            // cheap-gate every entry, parse until
            // 500 valid.
            val examined = arr.length()
            data class Candidate(
                val index: Int,
                val pending: Boolean,
                val start: Long,
                val updated: Long
            )
            val copiesById =
                mutableMapOf<String, MutableList<Candidate>>()
            for (i in 0 until examined) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = OrderedIdListStore
                    .cheapCandidateAnnouncementId(obj)
                    ?: continue
                val cloudRaw = obj.opt("cloudPublished")
                val pending =
                    (obj.has("cloudPublished") &&
                        !obj.isNull("cloudPublished") &&
                        cloudRaw !is Boolean) ||
                        cloudRaw == false ||
                        obj.opt("needsRepush") == true ||
                        (obj.has("needsRepush") &&
                            !obj.isNull("needsRepush") &&
                            obj.opt("needsRepush")
                                !is Boolean)
                copiesById.getOrPut(id) { mutableListOf() }
                    .add(
                        Candidate(
                            index = i,
                            pending = pending,
                            // Round 45/46 Area C:
                            // ISO / alias stamps
                            // rank exactly as the
                            // parser reads them
                            // (shared alias lists,
                            // precedence, effective
                            // start rule).
                            start = OrderedIdListStore
                                .candidateEffectiveStartMillis(
                                    obj
                                ),
                            updated = OrderedIdListStore
                                .candidateUpdatedMillis(obj)
                        )
                    )
            }
            // Newest copy per id is the primary
            // (later index wins a tie, as before);
            // primaries rank pending-first, then
            // newest start, deterministic tiebreak.
            val primaries = copiesById.values.map { copies ->
                copies.sortedWith(
                    compareByDescending<Candidate> {
                        it.updated
                    }.thenByDescending { it.index }
                )
            }.sortedWith(
                compareByDescending<List<Candidate>> {
                    it.first().pending
                }.thenByDescending { it.first().start }
                    .thenByDescending { it.first().updated }
                    .thenBy { it.first().index }
            )
            buildList<AnnouncementItem> {
                for (copies in primaries) {
                    if (size >= 500) break
                    for (candidate in copies) {
                        val obj = arr.optJSONObject(
                            candidate.index
                        ) ?: continue
                        val item = AnnouncementItem
                            .fromJsonObject(obj)
                        if (item != null) {
                            add(item)
                            break
                        }
                    }
                }
            }
        } catch (_: Exception) {
            prefs.preserveCorruptRaw(KEY_ITEMS, raw)
            return emptyList()
        } catch (_: StackOverflowError) {
            prefs.preserveCorruptRaw(KEY_ITEMS, raw)
            return emptyList()
        }
        val deduped = buildList<AnnouncementItem> {
            val indexById = mutableMapOf<String, Int>()
            parsed.forEach { item ->
                val existingIndex = indexById[item.id]
                if (existingIndex == null) {
                    indexById[item.id] = size
                    add(item)
                } else if (item.updatedAtMillis >
                    this[existingIndex].updatedAtMillis
                ) {
                    this[existingIndex] = item
                }
            }
        }
        return capStoredAnnouncements(
            deduped, MAX_STORED_ANNOUNCEMENTS
        )
    }

    fun getAnnouncementById(context: Context, announcementId: String): AnnouncementItem? {
        if (announcementId.isBlank()) return null
        return getAllAnnouncements(context).firstOrNull { it.id == announcementId }
    }

    fun getActiveAnnouncementsAt(context: Context, nowMillis: Long): List<AnnouncementItem> {
        return getAllAnnouncements(context).filter { item ->
            nowMillis in item.effectiveStartAtMillis..item.endAtMillis
        }
    }

    /**
     * Round 9 Area C (P2-1): Home popup candidates partitioned
     * by owner. getActiveAnnouncementsAt is account-blind, so
     * owner A's preserved unpublished announcement popped up
     * on account B's Home (and B's dismiss/action recorded
     * against it). Only items dispatchable for [userId]
     * (isItemDispatchableForUser) are popup candidates.
     */
    fun getActiveAnnouncementsAtForUser(
        context: Context,
        nowMillis: Long,
        userId: String?
    ): List<AnnouncementItem> {
        val storeOwner = storeOwnerUserId(context)
        val pendingOwner = pendingOwnerUserId(context)
        return getActiveAnnouncementsAt(context, nowMillis).filter { item ->
            isItemDispatchableForUser(item, userId, storeOwner, pendingOwner)
        }
    }

    /**
     * Round 9 Area C (P2-3): is [stored] a pending ACTIVE
     * intent (unpause/edit) that a pause stamped
     * [pauseVersionMillis] must not clobber? Production
     * pending copies carried version 0 (the form never
     * stamped updatedAt), so the old `stored > pause`
     * compare never fired and every cloud pause destroyed
     * the pending unpause. The publish path now stamps a
     * provisional version, and a legacy unstamped pending
     * copy is treated as newer intent than a versioned
     * pause: preserving it costs at most a re-pause, while
     * clobbering loses the owner's edit for good. An
     * unversioned pause (0) still retracts — no proof of
     * order either way, and a pause must retract.
     */
    fun isPendingIntentNewerThanPause(
        stored: AnnouncementItem?,
        pauseVersionMillis: Long
    ): Boolean = stored != null && stored.active &&
        stored.isPendingWork &&
        pauseVersionMillis > 0L &&
        (stored.updatedAtMillis == 0L ||
            stored.updatedAtMillis > pauseVersionMillis)

    /**
     * Round 9 Area C (P3-7): midnight-retry still-due check,
     * partitioned by owner. The worker's inline check was
     * account-blind (another account's preserved pending item
     * armed a midnight retry into this session, judged
     * against the fallback user's cap) and ignored `active`
     * (a paused item armed it too). Only this user's active,
     * non-urgent, due, undispatched items count.
     */
    fun hasStillDueForMidnightRetry(
        context: Context,
        userId: String?,
        announcementId: String?,
        nowMillis: Long
    ): Boolean {
        val uid = userId?.takeIf { it.isNotBlank() } ?: return false
        val storeOwner = storeOwnerUserId(context)
        val pendingOwner = pendingOwnerUserId(context)
        return getAllAnnouncements(context).any { item ->
            (announcementId == null || item.id == announcementId) &&
                item.active &&
                !item.isUrgent &&
                isItemDispatchableForUser(item, uid, storeOwner, pendingOwner) &&
                !wasPushDispatched(context, item.id, item.updatedAtMillis) &&
                nowMillis in item.effectiveStartAtMillis..item.endAtMillis
        }
    }

    // Fix 119 (Round 7 A-P2-1): the dispatched flag is version-aware.
    // Entries are "id" (legacy, version unknown -> 0) or "id:version".
    // A re-push of a NEWER version (an edit, or an unpause) must flow;
    // only the same-or-older version is blocked. Callers with no version
    // (milestones) pass 0, which keeps the old "any dispatch blocks"
    // behaviour.
    fun wasPushDispatched(context: Context, announcementId: String, versionMillis: Long = 0L): Boolean {
        if (announcementId.isBlank()) return true
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val set = readDispatchedIds(prefs)
        return set.any { entry -> dispatchedEntryMatches(entry, announcementId, versionMillis) }
    }

    /**
     * Round 30 Area C (P3): ids in the dispatched guard —
     * a dispatched announcement whose store copy was
     * pruned still names itself here, which is what the
     * pre-API-26 legacy tray sweep derives hash ids from.
     */
    fun allDispatchedAnnouncementIds(context: Context): Set<String> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Round 31 Area C (P3-4): getStringSet throws
        // ClassCastException when the guard was stored
        // as another type — corrupt reads as empty for
        // this source only, never aborting the sweep.
        val set = readDispatchedIds(prefs)
        return set.map { dispatchedEntryId(it) }
            .filter { it.isNotBlank() }
            .toSet()
    }


    // Round 6 Area C (P3): dispatched-guard entries written under a
    // legacy milestone id ("milestone_0100000[:version]") belong to
    // the canonical id — compare canonically so the guard still
    // blocks, and mark/clear fold the variant away instead of
    // leaving a second identity beside the canonical entry.
    private fun canonicalGuardId(announcementId: String): String =
        MilestoneAnnouncementManager.canonicalMilestoneId(announcementId) ?: announcementId

    fun markPushDispatched(context: Context, announcementId: String, versionMillis: Long = 0L, syncCommit: Boolean = true) {
        AnnouncementStoreLock.withLock {
        // Round 37 Area C (F4): the dispatched set had
        // no length bound at all — an over-bound id
        // (never shown/stored, see the parser) must not
        // land a mega entry here either.
        if (!OrderedIdListStore
                .isStorableAnnouncementId(announcementId)
        ) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val guardId = canonicalGuardId(announcementId)
        val current = readDispatchedIds(prefs).toMutableSet()
        val kept = current.filterNot { canonicalGuardId(dispatchedEntryId(it)) == guardId }.toMutableSet()
        // Round 21 Area C (P3-1): marking never DOWNGRADES
        // the guard. The old replace wrote whatever version
        // the caller carried, so a stale delivery / stale
        // cloud sync / version-less mark landing after a
        // newer version was dispatched erased the newer
        // entry — wasPushDispatched(newer) went false and
        // the newer version could post a second time (a
        // bare entry blocks only version-less checks). The
        // guard keeps the highest version it has ever
        // recorded for the id (canonical variants included);
        // clearPushDispatched stays the explicit reset.
        val existingVersion = current
            .filter { canonicalGuardId(dispatchedEntryId(it)) == guardId }
            .maxOfOrNull { dispatchedEntryVersion(it) } ?: 0L
        val effectiveVersion = maxOf(versionMillis, existingVersion)
        // Round 14 Area C (P3-4): structured (escaped) entry —
        // a bare guard id ending in ":digits" stays bare.
        val markedEntry = encodeVersionedIdEntry(
            guardId,
            if (effectiveVersion > 0L) effectiveVersion else null
        )
        kept.add(markedEntry)
        // Round 38 Area C (NEW-1): marks alone bound the
        // guard too — a stream of marks with no save
        // between them grew it without limit. The entry
        // just marked (a retract re-mark included) and
        // every live store entry are protected; the
        // oldest-version non-live rest evict. The live
        // read runs only past the bound.
        val bounded = if (
            kept.size > MAX_DISPATCHED_GUARD_ENTRIES
        ) {
            pruneDispatchedEntries(
                kept,
                getAllAnnouncements(context)
                    .map { it.id }.toSet(),
                protectedEntry = markedEntry
            )
        } else {
            kept
        }
        val editor = prefs.edit()
            .putStringSet(KEY_DISPATCHED_PUSH_IDS, bounded)
        if (syncCommit) editor.commit() else editor.apply()
        }
    }

    fun clearPushDispatched(context: Context, announcementId: String, syncCommit: Boolean = false) {
        AnnouncementStoreLock.withLock {
        if (announcementId.isBlank()) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val guardId = canonicalGuardId(announcementId)
        val current = readDispatchedIds(prefs)
        val kept = current.filterNot { canonicalGuardId(dispatchedEntryId(it)) == guardId }.toSet()
        if (kept.size != current.size) {
            val editor = prefs.edit().putStringSet(KEY_DISPATCHED_PUSH_IDS, kept)
            if (syncCommit) editor.commit() else editor.apply()
        }
        }
    }

    // Round 13 Area C (P3-11): last-colon parse — ids may
    // contain ':' (see parseVersionedIdEntry).
    private fun dispatchedEntryId(entry: String): String =
        parseVersionedIdEntry(entry).first
    private fun dispatchedEntryVersion(entry: String): Long =
        parseVersionedIdEntry(entry).second ?: 0L

    private fun dispatchedEntryMatches(entry: String, announcementId: String, versionMillis: Long): Boolean {
        if (canonicalGuardId(dispatchedEntryId(entry)) != canonicalGuardId(announcementId)) return false
        // A legacy bare id (version 0) blocks only version-less checks;
        // a versioned re-push flows once and is then stamped.
        return versionMillis <= 0L || dispatchedEntryVersion(entry) >= versionMillis
    }

    fun removeAnnouncement(context: Context, announcementId: String, versionMillis: Long = 0L, syncCommit: Boolean = false) {
        AnnouncementStoreLock.withLock {
        if (announcementId.isBlank()) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = getAllAnnouncements(context)
        // Fix 128 (Round 8 A-P3-1): do NOT clear the dispatched flag —
        // a redelivered pre-pause/pre-delete push (FCM queue order is not
        // guaranteed) would re-post the retracted announcement. Re-mark
        // the dispatch at the retracted item's version instead: the same
        // version stays blocked, while a later edit/unpause (a NEW
        // version) still flows. The version comes from the caller when
        // known, else from the stored copy being removed. A re-created
        // item gets a NEW id anyway, so Fix 119's intent is preserved.
        // Fix (Round 11 C-NEW-6): when the stored copy is ALREADY gone
        // (a repeat removal — e.g. the FCM service's synchronous retract
        // followed by the async cancelScheduledAnnouncement), the version
        // falls back to the EXISTING dispatched entry instead of 0: the
        // repeat call re-marks the same guard instead of clearing it
        // (the Fix 135 pattern). A stored copy with version 0 keeps the
        // old clear behaviour — that is load-bearing for unversioned
        // (milestone) items, which must be dispatchable again if
        // re-earned. syncCommit writes through to disk at once, for
        // callers (FCM retracts) that must survive process death.
        val stored = existing.firstOrNull { it.id == announcementId }
        val version = if (versionMillis > 0L) versionMillis
            else stored?.updatedAtMillis
                ?: dispatchedEntryVersionFor(context, announcementId)
        val kept = existing.filterNot { it.id == announcementId }
        val itemsEditor = prefs.edit()
        putItems(itemsEditor, prefs, kept)
        if (syncCommit) itemsEditor.commit() else itemsEditor.apply()
        if (version > 0L) {
            markPushDispatched(context, announcementId, version, syncCommit = syncCommit)
        } else {
            clearPushDispatched(context, announcementId, syncCommit = syncCommit)
        }
        }
    }

    // Round 3 Area C (P1): a PAUSE must never delete a pending
    // offline edit. The pause paths (dispatcher, FCM retract,
    // cloud sync) used removeAnnouncement, so an owner who edited
    // offline and then paused (or whose edit was still unpublished
    // when a pause push/cloud copy arrived) lost the edit for
    // good — it never reached the cloud. A pending copy is kept,
    // marked paused so it cannot fire and its eventual re-push
    // publishes the edited-but-paused version; a fully published
    // copy is removed exactly as before (dispatched guard
    // re-marked by removeAnnouncement). Returns true when a
    // pending copy was preserved.
    fun removeAnnouncementPreservingPending(
        context: Context,
        announcementId: String,
        versionMillis: Long = 0L,
        syncCommit: Boolean = false
    ): Boolean = AnnouncementStoreLock.withLock {
        if (announcementId.isBlank()) return@withLock false
        val stored = getAnnouncementById(context, announcementId)
        // Round 6 Area C (P2): version compare — a pending ACTIVE
        // copy newer than the pause being applied is a pending
        // UNPAUSE (the owner unpaused offline / its re-push is
        // still owed, stamped with the newer version). Marking it
        // paused here destroyed that intent: its eventual publish
        // landed the paused version and the announcement stayed
        // paused. A stale pause (cloud sync / retract carrying an
        // older version) must not clobber it — preserve it exactly,
        // alarm included (the dispatcher's pause twin cancels the
        // alarm after this returns; see pauseScheduledAnnouncement,
        // which re-checks the same condition before cancelling).
        // An unknown pause version (0) keeps the old behaviour:
        // without a version there is no proof the pending copy is
        // newer, and a pause must still retract.
        // Round 9 Area C (P2-3): isPendingIntentNewerThanPause
        // also covers the production version-0 pending copy.
        if (isPendingIntentNewerThanPause(stored, versionMillis)) {
            return@withLock true
        }
        if (stored != null && (!stored.cloudPublished || stored.needsRepush)) {
            // Round 8 Area C (P3): the paused branch stamps too —
            // a pending edit preserved by a pause sat unstamped
            // (scheduleOrDispatch's paused branch returned before
            // ensureStoreOwner), so the next account adopted it.
            // Same attribution guard as saveAnnouncement.
            val prefs = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val storeOwner = readOwnerStamp(
                prefs, KEY_STORE_OWNER_USER_ID
            )
            val legacyPendingOwner = readOwnerStamp(
                prefs, KEY_PENDING_OWNER_USER_ID
            )
            // Round 38 Area C (NEW-7): corrupt stamps
            // attribute the preserved copy to nobody
            // (the sentinel is never stamped onto an
            // item); it stays unstamped and the corrupt
            // pending stamp blocks its dispatch/replay.
            val stampedOwner = stored.pendingOwnerUserId.takeIf { it.isNotBlank() }
                ?: storeOwner?.takeIf {
                    it != CORRUPT_OWNER_STAMP &&
                        (legacyPendingOwner == null || legacyPendingOwner == it)
                }
                ?: legacyPendingOwner
                    ?.takeIf { it != CORRUPT_OWNER_STAMP }
                ?: ""
            if (stored.active || stampedOwner != stored.pendingOwnerUserId) {
                val kept = getAllAnnouncements(context).map {
                    if (it.id == announcementId) {
                        it.copy(active = false, pendingOwnerUserId = stampedOwner)
                    } else it
                }
                val editor = prefs.edit()
                putItems(editor, prefs, kept)
                if (syncCommit) editor.commit() else editor.apply()
            }
            // Same dispatched guard as a removal: a redelivered
            // pre-pause push of this version must not re-post.
            val version = if (versionMillis > 0L) versionMillis else stored.updatedAtMillis
            if (version > 0L) {
                markPushDispatched(context, announcementId, version, syncCommit = syncCommit)
            }
            true
        } else {
            removeAnnouncement(context, announcementId, versionMillis, syncCommit)
            false
        }
    }

    // Round 11 C-NEW-6: the version of the dispatched entry for an id,
    // or 0 when no entry exists. Used by removeAnnouncement's repeat-
    // removal fallback above — a bare (version-0) entry reads as 0, so
    // the old clear path is preserved for unversioned items.
    private fun dispatchedEntryVersionFor(context: Context, announcementId: String): Long {
        if (announcementId.isBlank()) return 0L
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val set = readDispatchedIds(prefs)
        // Round 21 Area C (P3-1): the HIGHEST recorded
        // version — legacy + canonical entries for one id
        // can coexist, and firstOrNull read whichever the
        // set yielded, so a repeat removal could re-mark
        // (and, before the no-downgrade mark, downgrade to)
        // the older one.
        return set
            .filter {
                canonicalGuardId(dispatchedEntryId(it)) == canonicalGuardId(announcementId)
            }
            .maxOfOrNull { dispatchedEntryVersion(it) } ?: 0L
    }

    // Round 7 Area C (P2): owner stamps (see KEY_STORE_OWNER_USER_ID).
    // Round 33 Area C (P3-2): every typed prefs read in
    // this store goes through the shared safeGet*
    // helpers — a corrupt-typed value (owner stamps,
    // pending-delete owners, items, audience context,
    // frequency/global state) reads as its default for
    // that read instead of throwing ClassCastException
    // out of whichever path touched it first.
    // Round 38 Area C (NEW-7): preserving reads — a
    // corrupt stamp returns CORRUPT_OWNER_STAMP (never
    // null-as-absent), so every partition comparing
    // against a uid fails closed. Supersedes the
    // Round 33 corrupt-reads-as-null expectation for
    // these two stamps.
    fun storeOwnerUserId(context: Context): String? =
        readOwnerStamp(
            context.applicationContext.getSharedPreferences(
                PREFS_NAME, Context.MODE_PRIVATE
            ),
            KEY_STORE_OWNER_USER_ID
        )

    fun pendingOwnerUserId(context: Context): String? =
        readOwnerStamp(
            context.applicationContext.getSharedPreferences(
                PREFS_NAME, Context.MODE_PRIVATE
            ),
            KEY_PENDING_OWNER_USER_ID
        )

    /**
     * Stamp [userId] as store owner. Round 8 Area C (P2): legacy
     * unstamped pending work adopts [userId] per item ONLY when
     * no other account's pending work is preserved (legacy stamp
     * blank or already [userId]) — with A's work preserved, B
     * stamping the store must not re-attribute A's unstamped
     * items/deletes to B.
     */
    fun stampStoreOwner(context: Context, userId: String) {
        if (userId.isBlank()) return
        AnnouncementStoreLock.withLock {
            val prefs = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val legacyPendingOwner = readOwnerStamp(
                prefs, KEY_PENDING_OWNER_USER_ID
            )
            // Round 38 Area C (NEW-7): preserve a corrupt
            // store stamp aside before overwriting it,
            // and a corrupt pending stamp (sentinel,
            // neither null nor this user) blocks both
            // the pending-stamp write and the adoption
            // below — the previous account's unstamped
            // work is never re-attributed by a guess.
            // Round 39 Area C (F2): a corrupt STORE stamp
            // alone did not block adoption. Unstamped
            // pending work + corrupt store + absent
            // pending stamp: the sign-out clear removed
            // the store stamp, then this stamp adopted
            // the previous account's pending items and
            // deletes for the new account (and replay
            // deleted under the wrong account). Adoption
            // now requires the previous store stamp to
            // be genuinely absent/blank or this same
            // user (or the pending stamp to already name
            // this user); a corrupt or different previous
            // store stamp with unstamped pending work
            // blocks adoption exactly like a corrupt
            // pending stamp, and the pending stamp is
            // written as the sentinel (corrupt previous)
            // or the previous owner (different previous)
            // so dispatch/replay stay partitioned.
            val previousStoreOwner = readOwnerStamp(
                prefs, KEY_STORE_OWNER_USER_ID
            )
            val allBefore = getAllAnnouncements(context)
            val liveDeleteIdsBefore = OrderedIdListStore.read(
                prefs, KEY_PENDING_DELETE_IDS, MAX_PENDING_DELETES,
            plainAnnouncementIds = true
            )
            val deleteOwnersBefore = readPendingDeleteOwners(prefs)
            val hasUnstampedPending =
                allBefore.any {
                    it.isPendingWork &&
                        it.pendingOwnerUserId.isBlank()
                } || liveDeleteIdsBefore.any {
                    it !in deleteOwnersBefore
                }
            val storeAllowsAdoption =
                previousStoreOwner == null ||
                    previousStoreOwner == userId ||
                    legacyPendingOwner == userId ||
                    !hasUnstampedPending
            val editor = prefs.edit().putString(KEY_STORE_OWNER_USER_ID, userId)
            if (legacyPendingOwner == null) {
                when {
                    storeAllowsAdoption ->
                        editor.putString(
                            KEY_PENDING_OWNER_USER_ID, userId
                        )
                    previousStoreOwner ==
                        CORRUPT_OWNER_STAMP ->
                        editor.putString(
                            KEY_PENDING_OWNER_USER_ID,
                            CORRUPT_OWNER_STAMP
                        )
                    previousStoreOwner != null ->
                        editor.putString(
                            KEY_PENDING_OWNER_USER_ID,
                            previousStoreOwner
                        )
                }
            }
            if (storeAllowsAdoption &&
                (legacyPendingOwner == null ||
                    legacyPendingOwner == userId)
            ) {
                val all = getAllAnnouncements(context)
                if (all.any { it.isPendingWork && it.pendingOwnerUserId.isBlank() }) {
                    putItems(
                        editor, prefs,
                        all.map {
                            if (it.isPendingWork && it.pendingOwnerUserId.isBlank()) {
                                it.copy(pendingOwnerUserId = userId)
                            } else it
                        }
                    )
                }
                val liveDeleteIds = OrderedIdListStore.read(
                    prefs, KEY_PENDING_DELETE_IDS, MAX_PENDING_DELETES,
            plainAnnouncementIds = true
                )
                val owners = readPendingDeleteOwners(prefs)
                    .filterKeys { it in liveDeleteIds }.toMutableMap()
                var ownersChanged = false
                liveDeleteIds.forEach { id ->
                    if (id !in owners) {
                        owners[id] = userId
                        ownersChanged = true
                    }
                }
                if (ownersChanged) writePendingDeleteOwners(editor, owners, prefs)
            }
            editor.apply()
        }
    }

    /**
     * Round 8 Area C (P2): who owns [item]'s pending work — its
     * own stamp first, the legacy store-level stamp as fallback
     * for work queued before per-item stamps. Null = unstamped
     * legacy work (adopts the signed-in account).
     */
    fun pendingOwnerOf(
        item: AnnouncementItem,
        legacyPendingOwnerUserId: String?
    ): String? = item.pendingOwnerUserId.takeIf { it.isNotBlank() }
        ?: legacyPendingOwnerUserId?.takeIf { it.isNotBlank() }

    /**
     * Round 7 Area C (P2), per-item Round 8: may [item] dispatch
     * for [currentUserId]? A pending item belongs to ITS pending
     * owner (pendingOwnerOf); a published copy belongs to the
     * store owner. A blank stamp is legacy data and adopts the
     * current account (the sign-out clear stamps it from this
     * build on). No current user = never.
     */
    fun isItemDispatchableForUser(
        item: AnnouncementItem,
        currentUserId: String?,
        storeOwnerUserId: String?,
        pendingOwnerUserId: String?
    ): Boolean {
        val uid = currentUserId?.takeIf { it.isNotBlank() } ?: return false
        val owner = if (item.isPendingWork) {
            pendingOwnerOf(item, pendingOwnerUserId)
        } else {
            storeOwnerUserId
        }
        return owner.isNullOrBlank() || owner == uid
    }

    /**
     * Round 7 Area C (P2): sign-out / account-switch clear.
     * Dispatchable copies (fully published, nothing owed) are
     * removed with their dispatched guards, and the store-owner
     * stamp is dropped — the next account starts clean and its
     * own copies re-sync from cloud/FCM. Pending work is the
     * owner's local data ("your local data stays safe on this
     * phone"): unpublished edits and queued deletes survive,
     * stamped with their owner, and stay dispatch/publish-blocked
     * for every other account (isItemDispatchableForUser + the
     * retry guard). Returns the removed ids so the caller can
     * cancel their alarms/worker/tray copies.
     */
    fun clearForSignOutOrAccountSwitch(
        context: Context,
        signingOutUserId: String? = null
    ): List<String> =
        AnnouncementStoreLock.withLock {
            val prefs = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val storeOwner = readOwnerStamp(
                prefs, KEY_STORE_OWNER_USER_ID
            )
            val legacyPendingOwner = readOwnerStamp(
                prefs, KEY_PENDING_OWNER_USER_ID
            )
            // Round 8 Area C (P3): unstamped pending work is
            // stamped with the SIGNING-OUT uid (falling back to
            // the store owner). Before, a legacy unstamped item
            // with no store stamp survived sign-out ownerless and
            // stampStoreOwner adopted it for the NEXT account.
            // Partition guard: when another account's work is
            // already preserved (legacy stamp names them) and the
            // signing-out uid is someone else, unstamped work is
            // the preserved account's legacy work — stamp them,
            // not the signing-out user.
            val signingOutUid = signingOutUserId?.takeIf { it.isNotBlank() }
            // Round 38 Area C (NEW-7): with a corrupt
            // stamp the unstamped work's owner is
            // unprovable — attribute it to nobody (it
            // stays unstamped, blocked by the corrupt
            // pending stamp) instead of stamping the
            // signing-out uid or the sentinel onto it.
            val unstampedOwner = when {
                storeOwner == CORRUPT_OWNER_STAMP ||
                    legacyPendingOwner == CORRUPT_OWNER_STAMP -> null
                legacyPendingOwner != null &&
                    signingOutUid != null && legacyPendingOwner != signingOutUid ->
                    legacyPendingOwner
                else -> signingOutUid ?: storeOwner ?: legacyPendingOwner
            }
            val all = getAllAnnouncements(context)
            val (keptRaw, removed) = all.partition { it.isPendingWork }
            val kept = keptRaw.map {
                if (it.pendingOwnerUserId.isBlank() && unstampedOwner != null) {
                    it.copy(pendingOwnerUserId = unstampedOwner)
                } else it
            }
            val removedIds = removed.map { it.id }
            // Commit, not apply: the clear must survive the process
            // death that can follow a sign-out at once.
            val itemsEditor = prefs.edit()
            putItems(itemsEditor, prefs, kept)
            itemsEditor.commit()
            pruneDispatchedIds(
                prefs, kept.map { it.id }.toSet(),
                liveOnly = true
            )
            val editor = prefs.edit().remove(KEY_STORE_OWNER_USER_ID)
            val liveDeleteIds = OrderedIdListStore.read(
                prefs, KEY_PENDING_DELETE_IDS, MAX_PENDING_DELETES,
            plainAnnouncementIds = true
            )
            // Round 8 Area C (P2/P3): queued deletes partition the
            // same way — unstamped deletes take the signing-out
            // uid, stamped ones keep their owner across the clear.
            val deleteOwners = readPendingDeleteOwners(prefs)
                .filterKeys { it in liveDeleteIds }.toMutableMap()
            if (unstampedOwner != null) {
                liveDeleteIds.forEach { id ->
                    if (id !in deleteOwners) deleteOwners[id] = unstampedOwner
                }
            }
            writePendingDeleteOwners(editor, deleteOwners, prefs)
            val hasPendingWork = kept.isNotEmpty() || liveDeleteIds.isNotEmpty()
            if (hasPendingWork) {
                if (legacyPendingOwner == null) {
                    // Round 39 Area C (F2): unstamped work
                    // whose owner is unprovable (corrupt
                    // stamp, unstampedOwner null) keeps a
                    // sentinel pending stamp across the
                    // clear — removing the store stamp and
                    // leaving the pending stamp absent let
                    // the next account's stampStoreOwner
                    // adopt the work whole.
                    val hasUnstampedPending =
                        kept.any {
                            it.pendingOwnerUserId.isBlank()
                        } || liveDeleteIds.any {
                            it !in deleteOwners
                        }
                    when {
                        unstampedOwner != null ->
                            editor.putString(
                                KEY_PENDING_OWNER_USER_ID,
                                unstampedOwner
                            )
                        // Only a CORRUPT stamp poisons the
                        // partition; genuinely absent stamps
                        // stay absent, so legacy ownerless
                        // work still adopts at the next
                        // stamp (the F2 absent/blank rule).
                        hasUnstampedPending &&
                            (storeOwner ==
                                CORRUPT_OWNER_STAMP ||
                                legacyPendingOwner ==
                                CORRUPT_OWNER_STAMP) ->
                            editor.putString(
                                KEY_PENDING_OWNER_USER_ID,
                                CORRUPT_OWNER_STAMP
                            )
                    }
                }
            } else {
                editor.remove(KEY_PENDING_OWNER_USER_ID)
            }
            editor.commit()
            removedIds
        }

    fun resetForTest(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }
}

/**
 * Owner rule (16 Dec 2026): the weekly risala (booklet)
 * announcement shows at most ONCE per PKT day, only on the
 * launch day (Jumma) and the three days after it (Hafta,
 * Itwaar, Somwaar) — from Mangal it never shows again, online
 * or offline. The risala job writes TWO docs for one booklet
 * (`weekly_risala_<slug>` on launch day and
 * `weekly_risala_<slug>_reminder` a day later, each with a
 * 7-day window and no showOnce/cap fields), so the two docs
 * are one family here: impressions and acted-on are judged
 * across both, or the reminder repeats the same day the main
 * doc already showed. Pure logic — no Android state — so the
 * window/cap rules are unit-testable as-is.
 */
internal object RisalaAnnouncementPolicy {
    private const val RISALA_ID_PREFIX = "weekly_risala_"
    private const val REMINDER_SUFFIX = "_reminder"
    private const val RISALA_TITLE = "Weekly Booklet Announced"

    /** Launch day + the 3 days after it; day +4 (Mangal) is band. */
    const val WINDOW_DAYS_AFTER_LAUNCH = 3L

    fun isRisalaAnnouncement(announcement: AnnouncementItem): Boolean =
        announcement.id.startsWith(RISALA_ID_PREFIX) ||
            announcement.title.trim().equals(RISALA_TITLE, ignoreCase = true)

    /** Main doc id for a risala family (reminder -> main). */
    fun familyId(announcementId: String): String =
        announcementId.removeSuffix(REMINDER_SUFFIX)

    /** The OTHER doc of the family (main -> reminder and back). */
    fun siblingId(announcementId: String): String =
        if (announcementId.endsWith(REMINDER_SUFFIX)) {
            familyId(announcementId)
        } else {
            announcementId + REMINDER_SUFFIX
        }

    /**
     * Launch instant of the booklet this doc belongs to. The
     * reminder doc starts 24h after launch, so its start is
     * shifted back a day; the main doc starts at launch.
     * 0 = unknown (legacy/manual doc without a start).
     */
    fun launchDayMillis(announcement: AnnouncementItem): Long {
        val start = announcement.effectiveStartAtMillis
        if (start <= 0L) return 0L
        return if (announcement.id.endsWith(REMINDER_SUFFIX)) {
            start - AnnouncementItem.ONE_DAY_MILLIS
        } else {
            start
        }
    }

    private fun pktDate(epochMillis: Long): LocalDate {
        val safe = epochMillis.coerceIn(
            AnnouncementParser.MIN_TIMESTAMP_MILLIS,
            AnnouncementParser.MAX_TIMESTAMP_MILLIS
        )
        return Instant.ofEpochMilli(safe)
            .atZone(ZoneId.of("Asia/Karachi")).toLocalDate()
    }

    /**
     * True only inside the launch window AND not yet shown
     * today (PKT). [familyImpressionTimestamps] are the shows
     * of BOTH docs of the family (popup + push + direct).
     * Unknown launch (no start on the doc): the window anchors
     * on the first day it was actually shown, or today when it
     * has never shown — so it still dies 3 days after its
     * first show instead of living out a 7-day doc window.
     */
    fun isEligibleDay(
        announcement: AnnouncementItem,
        nowMillis: Long,
        familyImpressionTimestamps: List<Long>
    ): Boolean {
        val today = pktDate(nowMillis)
        val launchMillis = launchDayMillis(announcement)
        val anchor = when {
            launchMillis > 0L -> pktDate(launchMillis)
            familyImpressionTimestamps.isNotEmpty() ->
                pktDate(familyImpressionTimestamps.minOrNull() ?: nowMillis)
            else -> today
        }
        if (today.isBefore(anchor) ||
            today.isAfter(anchor.plusDays(WINDOW_DAYS_AFTER_LAUNCH))
        ) {
            return false
        }
        return familyImpressionTimestamps.none { pktDate(it) == today }
    }

    /** Window over (Mangal onwards) — for the tray-tap refusal. */
    fun isWindowExpired(
        announcement: AnnouncementItem,
        nowMillis: Long
    ): Boolean {
        val launchMillis = launchDayMillis(announcement)
        if (launchMillis <= 0L) return false
        return pktDate(nowMillis)
            .isAfter(pktDate(launchMillis).plusDays(WINDOW_DAYS_AFTER_LAUNCH))
    }
}

/**
 * Enforces app-open-only announcement frequency limits per user across ALL announcements
 * as well as per-announcement history, scheduled time windows, and audience targeting:
 * - Only inside [effectiveStartAtMillis, endAtMillis] window (never before scheduledAtMillis).
 * - Matches targetAudience (ALL, INCOMPLETE_DAILY_TARGET, or INACTIVE_DAYS with configurable X days).
 * - Minimum 10-minute gap between any two announcement shows.
 * - Configurable daily cap (3..5, default 3) per UTC calendar day (Fix 167).
 * - Rolling 7-day weekly cap of 21 shows.
 * - Dismissing makes the announcement eligible again after 10 minutes until caps or Join tap.
 * - Tapping the Join/action button marks acted-on so that announcement never shows again.
 */
object AnnouncementFrequencyStore {
    private const val PREFS_NAME = "one_crore_announcements_prefs"
    private const val KEY_DAILY_CAP = "configured_max_shows_per_day"
    // Round 3 Area C: frequency records are bounded. One
    // ann_state_* key per announcement ever shown accumulated
    // forever; past the cap the stalest records (oldest
    // last-shown/dismissed) drop. Their announcements' windows
    // have long ended, so no live suppression is lost.
    internal const val MAX_FREQUENCY_RECORDS = 200
    private const val MAX_IMPRESSION_TIMESTAMPS = 50
    const val SEVEN_DAYS_MILLIS = 7L * 24L * 60L * 60L * 1000L
    const val MIN_SHOW_INTERVAL_MILLIS = AnnouncementItem.MIN_SHOW_INTERVAL_MILLIS
    const val MIN_CONFIGURABLE_DAILY_CAP = AnnouncementItem.MIN_CONFIGURABLE_DAILY_CAP
    const val MAX_CONFIGURABLE_DAILY_CAP = AnnouncementItem.MAX_CONFIGURABLE_DAILY_CAP
    const val DEFAULT_DAILY_CAP = AnnouncementItem.DEFAULT_MAX_SHOWS_PER_DAY
    const val DEFAULT_WEEKLY_CAP = AnnouncementItem.DEFAULT_MAX_SHOWS_PER_WEEK

    @Volatile
    var configuredMaxShowsPerDay: Int = DEFAULT_DAILY_CAP
        set(value) {
            field = value.coerceIn(MIN_CONFIGURABLE_DAILY_CAP, MAX_CONFIGURABLE_DAILY_CAP)
        }

    // R4-D9: the 3..5/day cap is a real owner setting now, persisted here and
    // loaded at app start — it used to be a var nothing ever set, so the
    // "configurable" claim was dead and the cap was always 3 in practice.
    fun loadPersistedDailyCap(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        configuredMaxShowsPerDay = prefs.safeGetInt(KEY_DAILY_CAP, DEFAULT_DAILY_CAP)
    }

    fun setConfiguredMaxShowsPerDay(context: Context, value: Int) {
        AnnouncementStoreLock.withLock {
        configuredMaxShowsPerDay = value
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putInt(KEY_DAILY_CAP, configuredMaxShowsPerDay).apply()
        }
    }

    // Fix 167 (Round 10 L4-P3-1): the 10-min gap must not be bypassed
    // by moving the device clock. The old check was a wall-clock delta
    // `(nowMillis - lastShown) in 0 until minInterval` — a clock set
    // backwards yields a NEGATIVE delta, which is outside that range,
    // so the gap (and the dismiss suppression) passed at once. Every
    // record now also stamps SystemClock.elapsedRealtime() (monotonic,
    // immune to clock changes), and the gap delta is the LARGER of the
    // wall delta and the elapsed delta: a backwards wall clock can only
    // shrink the wall delta, never the elapsed one, so the gap can no
    // longer be opened by moving the clock — while a simulated future
    // time (tests, and callers passing an explicit nowMillis) still
    // opens the gap on schedule, because the wall delta carries it.
    // Records written before this fix carry no elapsed stamp (0): for
    // those the wall delta is used, clamped at 0, so a negative delta
    // still suppresses instead of passing.
    private fun gapDeltaMillis(
        lastShownAtMillis: Long,
        lastShownAtElapsedRealtime: Long,
        nowMillis: Long
    ): Long {
        if (lastShownAtMillis <= 0L) return Long.MAX_VALUE
        val wallDelta = nowMillis - lastShownAtMillis
        if (lastShownAtElapsedRealtime <= 0L) {
            return maxOf(wallDelta, 0L)
        }
        val elapsedDelta = SystemClock.elapsedRealtime() - lastShownAtElapsedRealtime
        // Round 3 Area C: after a reboot elapsedRealtime restarts
        // near 0, so a pre-reboot stamp yields a NEGATIVE elapsed
        // delta; with the wall clock also moved back both deltas
        // are negative and the old max() fell outside
        // `0 until minInterval`, opening the gap at once. A
        // negative delta is never evidence the gap passed — clamp
        // at 0 (within gap). A correct wall clock still opens the
        // gap after a reboot via wallDelta.
        return maxOf(wallDelta, elapsedDelta, 0L)
    }

    private fun isWithinGap(
        lastShownAtMillis: Long,
        lastShownAtElapsedRealtime: Long,
        nowMillis: Long,
        minIntervalMillis: Long
    ): Boolean {
        if (lastShownAtMillis <= 0L) return false
        return gapDeltaMillis(lastShownAtMillis, lastShownAtElapsedRealtime, nowMillis) in 0L until minIntervalMillis
    }

    // Fix 167 (Round 10 L4-P3-1): "today" is a UTC calendar day, not
    // the device-local day. A phone whose timezone (or clock) puts it
    // on a different local date than the rest of the world got a fresh
    // daily cap while everyone else was still capped, and vice versa.
    private fun utcLocalDate(epochMillis: Long): LocalDate {
        val safe = epochMillis.coerceIn(
            AnnouncementParser.MIN_TIMESTAMP_MILLIS,
            AnnouncementParser.MAX_TIMESTAMP_MILLIS
        )
        return Instant.ofEpochMilli(safe).atZone(ZoneOffset.UTC).toLocalDate()
    }

    // Fix 298 (owner order 4 Dec 2026): the show-once "one day" is the
    // owner's PKT calendar day, not the UTC day — a 1X announcement
    // starting 01:00 PKT must live until 05:00 PKT next morning is
    // wrong; UTC midnight (05:00 PKT) cut it off after 4 hours, and
    // one created 04:58 PKT had a ~2-minute window. The daily/weekly
    // caps keep their UTC bucketing (Fix 167); only the show-once
    // start day is PKT.
    private fun pktLocalDate(epochMillis: Long): LocalDate {
        val safe = epochMillis.coerceIn(
            AnnouncementParser.MIN_TIMESTAMP_MILLIS,
            AnnouncementParser.MAX_TIMESTAMP_MILLIS
        )
        return Instant.ofEpochMilli(safe).atZone(ZoneId.of("Asia/Karachi")).toLocalDate()
    }

    // Fix 298: a show-once announcement tapped from a stale tray
    // notification after its start day (PKT) must not resurrect.
    // Used by the notification-tap path, which deliberately does not
    // apply the full eligibility caps (a tap is a fresh show cycle).
    // Unknown start (<= 0, legacy data) never blocks.
    // Round 1 Area C: the show-once day is the later of the start
    // day and the last edit day. A typo edit the NEXT day is a new
    // version that must re-show (owner rule); before, the start-day
    // check blocked it forever. An edit before a future start does
    // not move the day earlier (max), and a version already shown
    // still never repeats (hasShownVersion / shownThisVersion).
    fun showOnceDayMillis(announcement: AnnouncementItem): Long =
        maxOf(announcement.effectiveStartAtMillis, announcement.updatedAtMillis)

    fun isShowOnceExpired(announcement: AnnouncementItem, nowMillis: Long = System.currentTimeMillis()): Boolean {
        if (!announcement.showOnce) return false
        if (showOnceDayMillis(announcement) <= 0L) return false
        return pktLocalDate(showOnceDayMillis(announcement)) != pktLocalDate(nowMillis)
    }

    // Fix 322 Step 3 (9 Dec 2026, full A–Z audit): the tray-tap path
    // deliberately bypasses the eligibility caps (a tap is a fresh show
    // cycle) — but show-once is not a cap, it is a once-ever promise.
    // The tap path never checked it, and direct shows never stamped
    // the version, so a show-once announcement could show twice via
    // tray tap + dismiss. These two helpers close that hole without
    // touching the daily/weekly budget (direct shows still never
    // consume it — only the version stamp is written).
    fun hasShownVersion(
        context: Context,
        userId: String,
        announcement: AnnouncementItem
    ): Boolean {
        // Owner rule (16 Dec 2026): show-once is pakka for EVERY
        // announcement, not only showOnce docs — a tray tap after
        // the popup already showed must not pop it up again.
        // Risala family ka cap din mein ek dafa hai, tray tap
        // samet (owner order 20 Dec 2026, neeche wala gate).
        if (RisalaAnnouncementPolicy.isRisalaAnnouncement(announcement)) {
            // Owner order 20 Dec 2026: risala din mein sirf ek
            // dafa — tray tap bhi. Aaj family (main+reminder)
            // impression lag chuka ho ya Download ho chuka ho to
            // tap par popup dobara nahi khulega.
            val record = readRecord(context, userId, announcement.id)
            val sibling = readRecord(
                context, userId,
                RisalaAnnouncementPolicy.siblingId(announcement.id)
            )
            if (record.actedOn || sibling.actedOn) return true
            val today = pktLocalDate(System.currentTimeMillis())
            return (record.impressionTimestamps +
                sibling.impressionTimestamps)
                .any { pktLocalDate(it) == today }
        }
        val record = readRecord(context, userId, announcement.id)
        // A showOnce doc keeps the old promise: a push post is
        // its one show, the tap does not re-pop it. Every other
        // announcement: the tap opens the popup once (the user
        // asking, button reachable) and is refused only after
        // that popup already showed — a push stamp alone
        // (lastSeenVersionMillis) must not refuse it.
        if (announcement.showOnce) {
            return if (announcement.updatedAtMillis > 0L) {
                record.lastSeenVersionMillis >= announcement.updatedAtMillis
            } else {
                record.impressionTimestamps.isNotEmpty()
            }
        }
        return if (announcement.updatedAtMillis > 0L) {
            record.popupSeenVersionMillis >= announcement.updatedAtMillis
        } else {
            record.popupShownAtMillis > 0L
        }
    }

    // Round 2 Area C: why a direct tray tap must not pop up. Only a
    // genuinely EXPIRED item (window ended / show-once day passed)
    // may be purged + tombstoned; PAUSED / FUTURE / ALREADY_SHOWN /
    // WRONG_AUDIENCE are all reversible states — the old refusal
    // branch tombstoned every one of them, so unpausing, the start
    // time arriving, or joining the audience could never bring the
    // announcement back, and an already-shown entry vanished from
    // Messages History. Audience is checked here too: the tap path
    // used to pop up targeted announcements for anyone who tapped.
    enum class DirectTapRefusal {
        NONE, PAUSED, FUTURE, EXPIRED, ALREADY_SHOWN, WRONG_AUDIENCE,
        // Risala window closed (Mangal onwards): refuse the
        // popup, but do NOT tombstone — EXPIRED would also purge
        // the Messages History entry, and the booklet archive
        // row is not the owner's "band" to delete.
        WINDOW_CLOSED
    }

    fun directTapRefusal(
        announcement: AnnouncementItem,
        nowMillis: Long = System.currentTimeMillis(),
        hasShownVersion: Boolean = false,
        audienceContext: AnnouncementAudienceContext? = null,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): DirectTapRefusal = when {
        nowMillis > announcement.endAtMillis ->
            DirectTapRefusal.EXPIRED
        nowMillis < announcement.effectiveStartAtMillis ->
            DirectTapRefusal.FUTURE
        !announcement.active -> DirectTapRefusal.PAUSED
        isShowOnceExpired(announcement, nowMillis) -> DirectTapRefusal.EXPIRED
        // Owner rule (16 Dec 2026): a risala tray tap from Mangal
        // onwards must not resurrect the booklet popup.
        RisalaAnnouncementPolicy.isRisalaAnnouncement(announcement) &&
            RisalaAnnouncementPolicy.isWindowExpired(announcement, nowMillis) ->
            DirectTapRefusal.WINDOW_CLOSED
        hasShownVersion -> DirectTapRefusal.ALREADY_SHOWN
        !isAudienceEligible(announcement, audienceContext, nowMillis, zoneId) ->
            DirectTapRefusal.WRONG_AUDIENCE
        else -> DirectTapRefusal.NONE
    }

    fun directTapShouldTombstone(refusal: DirectTapRefusal): Boolean =
        refusal == DirectTapRefusal.EXPIRED

    fun recordVersionSeen(
        context: Context,
        userId: String,
        announcement: AnnouncementItem
    ) {
        AnnouncementStoreLock.withLock {
        // Owner rule (16 Dec 2026): every announcement's seen
        // state is stamped on a direct show, not only showOnce
        // docs — this stamp is what stops the repeat.
        val current = readRecord(context, userId, announcement.id)
        val nowMillis = System.currentTimeMillis()
        // Stamped docs: the version stamp alone is the proof of show.
        // Unstamped (legacy) docs: there is no version to stamp, so
        // record one impression instead — the same fallback the
        // show-once gate in isEligibleToShow uses. No global record
        // is touched either way: the shared budget is unaffected.
        // A risala direct show must also land an impression:
        // the once-a-day cap reads impressions, so a tray-tap
        // show without one let the popup repeat the same day.
        val updatedTimestamps = if (announcement.updatedAtMillis > 0L &&
            !RisalaAnnouncementPolicy.isRisalaAnnouncement(announcement)
        ) {
            current.impressionTimestamps
        } else {
            (current.impressionTimestamps + nowMillis).filter { it >= nowMillis - SEVEN_DAYS_MILLIS }
        }
        writeRecord(
            context = context,
            userId = userId,
            announcementId = announcement.id,
            record = current.copy(
                impressionTimestamps = updatedTimestamps,
                // Round 4 Area C (P3): stamp the show itself. A
                // stamped show-once record carried only
                // lastSeenVersionMillis, so pruneFrequencyRecords
                // read it as never-shown (staleness 0) and evicted
                // it FIRST past the cap — the show-once promise
                // then broke and the announcement showed again.
                lastShownAtMillis = maxOf(current.lastShownAtMillis, nowMillis),
                lastShownAtElapsedRealtime = SystemClock.elapsedRealtime(),
                lastSeenVersionMillis = maxOf(current.lastSeenVersionMillis, announcement.updatedAtMillis),
                // The popup itself showed (direct tray-tap show):
                // the next tap is the repeat that must refuse.
                popupSeenVersionMillis = maxOf(
                    current.popupSeenVersionMillis, announcement.updatedAtMillis
                ),
                popupShownAtMillis = maxOf(current.popupShownAtMillis, nowMillis)
            )
        )
        }
    }

    // Round 42 Area C (F3): length-prefixed key
    // segments — ann_state_a_b_c no longer collides
    // user a_b/ann c with user a/ann b_c, blank
    // user is its own segment (never the shared
    // "default" account), and a mega user id hashes
    // to a bounded segment instead of minting a
    // mega key. Legacy keys read-migrate once.
    internal fun userKeySegment(userId: String): String {
        val clean = userId.trim()
        if (clean.length > 128) {
            val digest = java.security.MessageDigest
                .getInstance("SHA-256")
                .digest(clean.toByteArray(Charsets.UTF_8))
            return "h" + digest.joinToString("") {
                "%02x".format(it)
            }.take(32) + "_" + clean.length
        }
        return "${clean.length}_$clean"
    }

    private fun segmentKey(
        prefix: String,
        userId: String,
        announcementId: String? = null
    ): String {
        val user = userKeySegment(userId)
        return if (announcementId == null) {
            "${prefix}v2_$user"
        } else {
            "${prefix}v2_${user}_" +
                "${announcementId.length}_$announcementId"
        }
    }

    internal fun stateKey(
        userId: String,
        announcementId: String
    ): String = segmentKey("ann_state_", userId, announcementId)

    private fun legacyStateKey(
        userId: String,
        announcementId: String
    ): String = "ann_state_" +
        userId.trim().ifBlank { "default" } +
        "_$announcementId"

    private fun globalStateKey(userId: String): String =
        segmentKey("ann_global_", userId)

    private fun audienceContextKey(userId: String): String =
        segmentKey("ann_audience_ctx_", userId)

    private fun pushGlobalStateKey(userId: String): String =
        segmentKey("ann_push_global_", userId)

    private fun legacyUserKey(
        prefix: String,
        userId: String
    ): String = prefix +
        userId.trim().ifBlank { "default" }

    fun isAudienceEligible(
        announcement: AnnouncementItem,
        audienceContext: AnnouncementAudienceContext?,
        nowMillis: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Boolean {
        return when (announcement.targetAudience) {
            AnnouncementAudience.ALL -> true
            // Round 1 Area C: unknown audience and unknown user state
            // both fail closed — a targeted announcement must not
            // show to someone we cannot prove is in the audience.
            AnnouncementAudience.UNKNOWN -> false
            AnnouncementAudience.INCOMPLETE_DAILY_TARGET -> {
                if (audienceContext == null) return false
                // Round 41 Area A F4: clamped pair.
                val target = com.example
                    .boundedDisplayDailyTarget(
                        audienceContext.dailyTarget
                    ).toLong()
                com.example.boundedDisplayCount(
                    audienceContext.todayCount
                ) < target
            }
            AnnouncementAudience.INACTIVE_DAYS -> {
                if (audienceContext == null) return false
                if (audienceContext.todayCount > 0L) {
                    return false
                }
                val requiredDays = announcement.inactiveDaysThreshold.coerceIn(
                    1, AnnouncementItem.MAX_INACTIVE_DAYS_THRESHOLD
                )
                val requiredMillis = requiredDays.toLong() * AnnouncementItem.ONE_DAY_MILLIS
                // Fix R5-A-P3-5 (Round 5): the rule is elapsed time since
                // the last counted day. The calendar-day branch that used
                // to sit here was dead — both resolvers always populate
                // lastActiveAtMillis whenever a counted day exists — so it
                // is deleted, not kept as a second opinion.
                return if (audienceContext.lastActiveAtMillis > 0L) {
                    (nowMillis - audienceContext.lastActiveAtMillis) >= requiredMillis
                } else {
                    false
                }
            }
        }
    }

    // Round 1 Area C: the cached audience context carries when it
    // was written. todayCount is only true for its own local date,
    // and even same-day it goes stale as the user counts — an
    // unstamped/yesterday/old cache used to decide eligibility.
    private const val AUDIENCE_CACHE_MAX_AGE_MILLIS = 2L * 60L * 60L * 1000L

    fun cacheAudienceContext(
        context: Context,
        userId: String,
        audienceContext: AnnouncementAudienceContext,
        nowMillis: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault()
    ) {
        AnnouncementStoreLock.withLock {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val obj = JSONObject().apply {
            put("todayCount", audienceContext.todayCount)
            put("dailyTarget", audienceContext.dailyTarget)
            put("lastActiveAtMillis", audienceContext.lastActiveAtMillis)
            if (!audienceContext.latestActiveDateKey.isNullOrBlank()) {
                put("latestActiveDateKey", audienceContext.latestActiveDateKey)
            }
            put("cachedAtMillis", nowMillis)
            put(
                "cachedDateKey",
                Instant.ofEpochMilli(nowMillis).atZone(zoneId).toLocalDate().toString()
            )
        }
        // Cluster C (R54): the write also
        // drops the legacy slot — left
        // behind, a stale legacy cache
        // beside the fresh v2 one made
        // freshness ambiguous on read.
        prefs.edit()
            .putString(audienceContextKey(userId), obj.toString())
            .remove(
                legacyUserKey(
                    "ann_audience_ctx_", userId
                )
            ).apply()
        }
    }

    fun readCachedAudienceContext(
        context: Context,
        userId: String,
        nowMillis: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault()
    ): AnnouncementAudienceContext? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Round 37 Area C (F2): present-but-corrupt is
        // preserved aside before the next cache write
        // overwrites the slot, like every other slot
        // in this store (a stale-but-valid cache is
        // not corrupt and overwrites as before).
        // Cluster C (R54): BOTH slots are
        // judged, fresher cachedAtMillis
        // wins. The v2 slot alone decided
        // before: the first read migrated
        // the legacy cache to v2 and
        // removed the legacy slot, so a
        // later legacy write (an older
        // build's cache, todayCount 2.0)
        // was shadowed whole by the stale
        // migrated copy (2.9, read as the
        // fractional default 0). A tie
        // goes to the legacy slot: it can
        // only reappear after migration /
        // a v2 cache write removed it, so
        // its presence is the later write.
        // The loser slot is dropped, the
        // winner lands on v2 — the same
        // both-slots rule readFrequencyObject
        // applies to the record slots.
        val currentRaw = readFrequencyRaw(
            prefs, audienceContextKey(userId)
        )
        val legacyKey =
            legacyUserKey("ann_audience_ctx_", userId)
        val legacyRaw = readFrequencyRaw(
            prefs, legacyKey
        )
        fun cachedStamp(raw: String?): Long =
            if (raw == null) {
                Long.MIN_VALUE
            } else {
                try {
                    OrderedIdListStore.stampValueOrZero(
                        JSONObject(raw)
                            .opt("cachedAtMillis")
                    )
                } catch (_: Exception) {
                    Long.MIN_VALUE
                }
            }
        val raw = when {
            legacyRaw == null -> currentRaw
            currentRaw == null ||
                cachedStamp(legacyRaw) >=
                cachedStamp(currentRaw) -> {
                prefs.edit()
                    .putString(
                        audienceContextKey(userId),
                        legacyRaw
                    )
                    .remove(legacyKey).apply()
                legacyRaw
            }
            else -> {
                // Stale legacy beside a
                // fresher v2 cache: drop it
                // so it is not re-judged (or
                // resurrected) on every read.
                // A corrupt legacy raw is
                // preserved aside first, like
                // readFrequencyObject does.
                if (cachedStamp(legacyRaw) ==
                    Long.MIN_VALUE
                ) {
                    prefs.preserveCorruptRaw(
                        legacyKey, legacyRaw
                    )
                }
                prefs.edit().remove(legacyKey).apply()
                currentRaw
            }
        }
        if (raw == null) return null
        return try {
            val obj = JSONObject(raw)
            val cachedAtMillis =
                OrderedIdListStore.stampValueOrZero(
                    obj.opt("cachedAtMillis")
                )
            val cachedDateKey = if (obj.isNull("cachedDateKey")) "" else obj.optString("cachedDateKey", "")
            val todayKey = Instant.ofEpochMilli(
                nowMillis.coerceIn(
                    AnnouncementParser.MIN_TIMESTAMP_MILLIS,
                    AnnouncementParser.MAX_TIMESTAMP_MILLIS
                )
            ).atZone(zoneId).toLocalDate().toString()
            // Legacy unstamped cache, another date, a future stamp
            // (clock moved), or too old: not evidence about today.
            if (cachedAtMillis <= 0L || cachedDateKey != todayKey ||
                nowMillis - cachedAtMillis !in 0..AUDIENCE_CACHE_MAX_AGE_MILLIS
            ) {
                return null
            }
            // Round 38 Area C (minor): clamp the cached
            // values on read — a corrupt/hand-edited
            // cache carried a negative or mega todayCount
            // / dailyTarget and a future last-active
            // stamp straight into the eligibility judge.
            AnnouncementAudienceContext(
                // Round 54 Area C (F12): exact-
                // integral like the caps — a
                // fractional cached count/target
                // floored through optLong/optInt
                // into a value never stated.
                todayCount = AnnouncementParser
                    .parseBoundedInt(
                        obj.opt("todayCount"),
                        minVal = 0,
                        maxVal = 1_000_000_000,
                        defaultVal = 0
                    ).toLong(),
                dailyTarget = AnnouncementParser
                    .parseBoundedInt(
                        obj.opt("dailyTarget"),
                        minVal = 1,
                        maxVal = 1_000_000_000,
                        defaultVal = 2600
                    ),
                lastActiveAtMillis =
                    OrderedIdListStore.stampValueOrZero(
                        obj.opt("lastActiveAtMillis")
                    ).coerceIn(0L, maxOf(nowMillis, 0L)),
                latestActiveDateKey = if (obj.isNull("latestActiveDateKey")) {
                    null
                } else {
                    obj.optString("latestActiveDateKey", "")
                        .takeIf { it.isNotBlank() && it.length <= 32 }
                }
            )
        } catch (_: Exception) {
            prefs.preserveCorruptRaw(
                audienceContextKey(userId), raw
            )
            null
        }
    }

    // Fix 70 (Round 1, owner definition): "inactive" means the user has not
    // COUNTED durood for X days. Opening the app does NOT refresh it — only
    // a counted day does. The old app-open tracking (recordUserAppOpen +
    // prior-session snapshot) made daily openers look active forever, so it
    // is deleted outright; last-active now comes only from counted days
    // (latestPastDayMillis in the two resolvers) plus the todayCount > 0
    // override. With opens out of the value entirely, the popup and push
    // paths can no longer disagree about the same user.
    fun isEligibleToShow(
        context: Context,
        userId: String,
        announcement: AnnouncementItem,
        nowMillis: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
        globalDailyCap: Int = configuredMaxShowsPerDay,
        globalWeeklyCap: Int = DEFAULT_WEEKLY_CAP,
        minIntervalMillis: Long = MIN_SHOW_INTERVAL_MILLIS,
        audienceContext: AnnouncementAudienceContext? = null
    ): Boolean {
        // Round 37 Area C (F4): never show what cannot
        // be tombstoned — a directly-constructed item
        // past the uniform id bound (the parser already
        // rejects it) is eligible for nothing.
        if (!OrderedIdListStore
                .isStorableAnnouncementId(announcement.id)
        ) {
            return false
        }
        if (nowMillis < announcement.effectiveStartAtMillis || nowMillis > announcement.endAtMillis) {
            return false
        }
        // Fix 113 (Round 6 P2-1): a paused announcement is eligible for
        // nothing — popup, push or dispatch — until the owner unpauses it.
        // isEligibleForPush already checks this; the popup path did not,
        // and stored items reloaded as active because the JSON round-trip
        // dropped the flag.
        if (!announcement.active) {
            return false
        }
        if (MilestoneAnnouncementManager.isMilestoneCompletedForUser(context, userId, announcement.id)) {
            return false
        }

        // Round 31 Area C (P4): judge the cached audience
        // context at the CALLER's now/zone — the defaults
        // re-read the wall clock, so a check pinned to a
        // passed instant (tests, scheduled dispatch)
        // resolved eligibility against a different day.
        val resolvedAudienceContext = audienceContext
            ?: readCachedAudienceContext(context, userId, nowMillis, zoneId)
        if (!isAudienceEligible(announcement, resolvedAudienceContext, nowMillis, zoneId)) {
            return false
        }

        val record = readRecord(context, userId, announcement.id)
        // Fix 109 (owner order 29 Nov 2026: a correction must reach
        // EVERYONE): an edit is a NEW version. actedOn suppresses only the
        // version the user acted on — if the announcement was edited after
        // they saw it (updatedAt newer than the highest version they have
        // seen), the correction is eligible again. The same "new version"
        // bypasses the daily/weekly caps below ONCE: the first show of the
        // new version records lastSeenVersion, so later checks use the
        // normal caps. The 10-min cooldowns are NOT bypassed, so a push +
        // popup of the same correction cannot double-fire within minutes.
        // updatedAt 0 (unstamped doc) never counts as new — old behaviour.
        val isNewVersion = announcement.updatedAtMillis > 0L &&
            announcement.updatedAtMillis > record.lastSeenVersionMillis
        if (record.actedOn && !isNewVersion) {
            return false
        }

        // Owner rule (16 Dec 2026): koi announcement bar bar nahi.
        // The weekly risala is the one exception with its own
        // rhythm — once per PKT day, launch day + 3 days only
        // (Jumma -> Hafta/Itwaar/Somwaar, Mangal se band), judged
        // across the main + reminder docs as one family, offline
        // included (this gate reads only local state). Every
        // other announcement is show-once per version: after one
        // show (popup or push, either stamps the version) it
        // never shows again until an edit mints a new version —
        // the Fix 109 correction path. Dismissing no longer
        // re-arms it after 10 minutes.
        val isRisala = RisalaAnnouncementPolicy
            .isRisalaAnnouncement(announcement)
        if (isRisala) {
            // BOTH docs of the family, whichever one is being
            // judged: reading only the main record here meant a
            // reminder push/show earlier today (or a Download
            // tap on the reminder) never blocked the main doc,
            // so the same booklet showed twice in one day.
            val siblingRecord = readRecord(
                context, userId,
                RisalaAnnouncementPolicy.siblingId(announcement.id)
            )
            // Download tap on either doc ends the family.
            if (record.actedOn || siblingRecord.actedOn) {
                return false
            }
            if (!RisalaAnnouncementPolicy.isEligibleDay(
                    announcement = announcement,
                    nowMillis = nowMillis,
                    familyImpressionTimestamps =
                        record.impressionTimestamps +
                            siblingRecord.impressionTimestamps
                )
            ) {
                return false
            }
        } else {
            val shownThisVersion = if (announcement.updatedAtMillis > 0L) {
                record.lastSeenVersionMillis >= announcement.updatedAtMillis
            } else {
                record.impressionTimestamps.isNotEmpty()
            }
            if (shownThisVersion) {
                return false
            }
        }

        // Fix 297 (owner order 4 Dec 2026: "sirf ek martaba" option):
        // a show-once announcement is eligible only on its start day,
        // and only until this version has been shown once. After one
        // show (recordShown stamps lastSeenVersionMillis) — or after
        // the start day passes — it never shows again, next day
        // included. isEligibleForPush delegates here, so the gate
        // covers both the popup and the push. The start day is the
        // PKT calendar day (Fix 298), not UTC.
        if (announcement.showOnce && !isRisala) {
            // Round 3 Area C: unknown start (<= 0) is consistent
            // with isShowOnceExpired / the direct-tap path — it
            // never blocks on the day check (the version/impression
            // check below is the once-ever guard). Before, this
            // branch compared pktLocalDate(0) to today and blocked
            // forever while the tap path allowed it.
            if (isShowOnceExpired(announcement, nowMillis)) {
                return false
            }
            val shownThisVersion = if (announcement.updatedAtMillis > 0L) {
                record.lastSeenVersionMillis >= announcement.updatedAtMillis
            } else {
                record.impressionTimestamps.isNotEmpty()
            }
            if (shownThisVersion) {
                return false
            }
        }

        // Round 1 P2: dismissing suppresses for one interval (10 min), then
        // the announcement is eligible again — urgent ones too. This check
        // sits before the urgent bypass on purpose: urgent bypasses the
        // caps, not a dismissal the user just made. (Fix 167: the gap is
        // elapsed-aware — a backwards clock no longer opens it.)
        if (isWithinGap(
                record.dismissedAtMillis,
                record.dismissedAtElapsedRealtime,
                nowMillis,
                minIntervalMillis
            )
        ) {
            return false
        }

        val weekStartMillis = nowMillis - SEVEN_DAYS_MILLIS
        // Fix 167 (Round 10 L4-P3-1): "today" is bucketed in UTC, not in
        // the device-local zone (see utcLocalDate). The zoneId parameter
        // is kept for signature compatibility only.
        val todayUtc = utcLocalDate(nowMillis)
        val effectiveGlobalDailyCap = globalDailyCap.coerceIn(
            MIN_CONFIGURABLE_DAILY_CAP,
            MAX_CONFIGURABLE_DAILY_CAP
        )
        // Round 14 Area C (P3-3): the global weekly ceiling is
        // bounded the same way (21/week product cap).
        val effectiveGlobalWeeklyCap = globalWeeklyCap.coerceIn(
            1, AnnouncementItem.MAX_SHOWS_PER_WEEK_LIMIT
        )

        // 1. Cross-announcement (global) cooldown & daily/weekly ceilings —
        // ONE shared budget across both channels (Fix 73, Round 2): the
        // popup and push impressions are SUMMED against the same cap, so
        // cap-many pushes + cap-many popups can no longer total 2x the cap.
        // (The old code checked each channel against the full cap
        // separately while the comment claimed a shared budget.)
        val globalRecord = readGlobalRecord(context, userId)
        val pushRecord = readPushGlobalRecord(context, userId)
        // Fix 167 (Round 10 L4-P3-1): elapsed-aware gaps — a backwards
        // clock no longer opens the cooldown (see isWithinGap).
        if (isWithinGap(
                globalRecord.lastShownAtMillis,
                globalRecord.lastShownAtElapsedRealtime,
                nowMillis,
                minIntervalMillis
            )
        ) {
            return false
        }
        if (isWithinGap(
                pushRecord.lastShownAtMillis,
                pushRecord.lastShownAtElapsedRealtime,
                nowMillis,
                minIntervalMillis
            )
        ) {
            return false
        }
        // 2. Per-announcement cooldown.
        // Fix 167 (Round 10 L4-P3-1): elapsed-aware gap (see isWithinGap).
        if (isWithinGap(
                record.lastShownAtMillis,
                record.lastShownAtElapsedRealtime,
                nowMillis,
                minIntervalMillis
            )
        ) {
            return false
        }

        // Fix 322 Step 3 (9 Dec 2026, full A–Z audit): urgent used to
        // return true BEFORE the gap checks, so one urgent item could
        // push AND pop up within the same minute and re-show on every
        // open. Urgent still bypasses the daily/weekly CEILINGS below
        // — but the 10-min gaps above apply to urgent too, exactly as
        // the Fix 109 comment promises ("The 10-min cooldowns are NOT
        // bypassed"). The per-doc gap works for urgent because
        // recordShown/recordPushShown stamp the doc record for urgent
        // as well; the global gap bites when the previous show was a
        // normal one (urgent shows deliberately do not consume the
        // shared budget).
        // Urgent owner announcements bypass the 3/day and 21/week caps
        // while still respecting schedule windows, audience targeting,
        // and once-dismissed/acted suppression.
        if (announcement.isUrgent) {
            return true
        }

        // Fix 109: a version the user has never seen bypasses the
        // daily/weekly ceilings (global + per-announcement) once — the
        // correction must reach everyone, including users at the cap. The
        // 10-min cooldowns above still apply.
        if (!isNewVersion) {
            val globalImpressionsInLastWeek = globalRecord.impressionTimestamps.count { it >= weekStartMillis }
            val pushImpressionsInLastWeek = pushRecord.impressionTimestamps.count { it >= weekStartMillis }
            if (globalImpressionsInLastWeek + pushImpressionsInLastWeek >= effectiveGlobalWeeklyCap) {
                return false
            }
            val globalImpressionsToday = globalRecord.impressionTimestamps.count { ts ->
                utcLocalDate(ts) == todayUtc
            }
            val pushImpressionsToday = pushRecord.impressionTimestamps.count { ts ->
                utcLocalDate(ts) == todayUtc
            }
            if (globalImpressionsToday + pushImpressionsToday >= effectiveGlobalDailyCap) {
                return false
            }
        }

        // Per-announcement daily/weekly ceilings (the cooldown moved
        // above, next to the global gap — see Fix 322 Step 3).
        if (!isNewVersion) {
            // Round 14 Area C (P3-3): bounded at eligibility
            // too, whatever constructed the item.
            val docDailyCap = announcement.maxShowsPerDay.coerceIn(
                1, AnnouncementItem.MAX_SHOWS_PER_DAY_LIMIT
            )
            val docWeeklyCap = announcement.maxShowsPerWeek.coerceIn(
                1, AnnouncementItem.MAX_SHOWS_PER_WEEK_LIMIT
            )

            val docImpressionsInLastWeek = record.impressionTimestamps.count { it >= weekStartMillis }
            if (docImpressionsInLastWeek >= docWeeklyCap) {
                return false
            }

            val docImpressionsToday = record.impressionTimestamps.count { ts ->
                utcLocalDate(ts) == todayUtc
            }
            if (docImpressionsToday >= docDailyCap) {
                return false
            }
        }

        return true
    }

    /**
     * Evaluates whether an incoming or scheduled push notification is eligible to post for this
     * user right now (enforcing scheduledAt, audience targeting, 10-min gap, 3/day cap, 21/week cap,
     * unless isUrgent is true).
     */
    fun isEligibleForPush(
        context: Context,
        userId: String,
        announcement: AnnouncementItem,
        nowMillis: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
        audienceContext: AnnouncementAudienceContext? = null
    ): Boolean {
        // Fix R5-S-P3-3 (Round 5): a paused announcement is eligible for
        // nothing — popup, push or dispatch — until the owner unpauses it.
        if (!announcement.active) return false
        if (!isEligibleToShow(
                context = context,
                userId = userId,
                announcement = announcement,
                nowMillis = nowMillis,
                zoneId = zoneId,
                audienceContext = audienceContext
            )
        ) {
            return false
        }
        val pushRecord = readPushGlobalRecord(context, userId)
        // Fix 167 (Round 10 L4-P3-1): elapsed-aware gap (see isWithinGap).
        // Fix 322 Step 3: this gap applies to urgent too — an urgent
        // push must not fire within 10 min of the last push. Urgent
        // still bypasses the push ceilings below.
        if (isWithinGap(
                pushRecord.lastShownAtMillis,
                pushRecord.lastShownAtElapsedRealtime,
                nowMillis,
                MIN_SHOW_INTERVAL_MILLIS
            )
        ) {
            return false
        }
        if (announcement.isUrgent) {
            return true
        }
        // Fix 109: a version the user has never seen bypasses the push
        // weekly/daily caps once — otherwise the correction's push would be
        // blocked for capped users even though the popup is allowed. The
        // 10-min push cooldown above still applies, and the first show of
        // the new version records it (recordPushShown), so later checks use
        // the normal caps.
        val pushRecordForVersion = readRecord(context, userId, announcement.id)
        val isNewVersionForPush = announcement.updatedAtMillis > 0L &&
            announcement.updatedAtMillis > pushRecordForVersion.lastSeenVersionMillis
        if (!isNewVersionForPush) {
            val weekStartMillis = nowMillis - SEVEN_DAYS_MILLIS
            if (pushRecord.impressionTimestamps.count { it >= weekStartMillis } >= DEFAULT_WEEKLY_CAP) {
                return false
            }
            // Fix 167 (Round 10 L4-P3-1): "today" is bucketed in UTC
            // (see utcLocalDate), not in the device-local zone.
            val todayUtc = utcLocalDate(nowMillis)
            val effectiveDailyCap = configuredMaxShowsPerDay.coerceIn(
                MIN_CONFIGURABLE_DAILY_CAP,
                MAX_CONFIGURABLE_DAILY_CAP
            )
            val pushesToday = pushRecord.impressionTimestamps.count { ts ->
                utcLocalDate(ts) == todayUtc
            }
            return pushesToday < effectiveDailyCap
        }
        return true
    }

    // Fix (Round 11 C-NEW-7): is the per-day push cap the thing blocking
    // new pushes right now? Mirrors only the daily-cap leg of
    // isEligibleForPush (UTC-day bucket, configured cap) — no new-version
    // bypass, no 10-min gap. The FCM retry worker uses it to decide
    // whether a still-due item is cap-suppressed and therefore worth a
    // second retry at the UTC-midnight cap reset.
    fun isDailyPushCapReached(
        context: Context,
        userId: String,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean {
        val pushRecord = readPushGlobalRecord(context, userId)
        val todayUtc = utcLocalDate(nowMillis)
        val effectiveDailyCap = configuredMaxShowsPerDay.coerceIn(
            MIN_CONFIGURABLE_DAILY_CAP,
            MAX_CONFIGURABLE_DAILY_CAP
        )
        val pushesToday = pushRecord.impressionTimestamps.count { ts ->
            utcLocalDate(ts) == todayUtc
        }
        return pushesToday >= effectiveDailyCap
    }

    fun recordPushSent(
        context: Context,
        userId: String,
        nowMillis: Long = System.currentTimeMillis()
    ) {
        AnnouncementStoreLock.withLock {
        val cutoffMillis = nowMillis - SEVEN_DAYS_MILLIS
        val current = readPushGlobalRecord(context, userId)
        val updated = (current.impressionTimestamps + nowMillis).filter { it >= cutoffMillis }
        writePushGlobalRecord(
            context = context,
            userId = userId,
            record = current.copy(
                impressionTimestamps = updated,
                lastShownAtMillis = maxOf(current.lastShownAtMillis, nowMillis),
                // Fix 167 (Round 10 L4-P3-1): stamp the monotonic clock
                // for the gap (see gapDeltaMillis).
                lastShownAtElapsedRealtime = SystemClock.elapsedRealtime()
            )
        )
        }
    }

    // Fix 73 (Round 2): a push show must count toward the announcement's
    // own maxShowsPerDay exactly like a popup show does — otherwise one
    // announcement could show 1x by push + 3x by popup despite a cap of 3.
    // Writes the per-announcement record (like recordShown's doc part,
    // urgent included) plus the push global record (urgent excluded, like
    // recordPushSent's callers did). Does NOT touch the popup global record,
    // so one push still consumes exactly one slot of the shared budget.
    fun recordPushShown(
        context: Context,
        userId: String,
        announcement: AnnouncementItem,
        nowMillis: Long = System.currentTimeMillis()
    ) {
        AnnouncementStoreLock.withLock {
        val cutoffMillis = nowMillis - SEVEN_DAYS_MILLIS
        val currentDoc = readRecord(context, userId, announcement.id)
        val updatedDocTimestamps = (currentDoc.impressionTimestamps + nowMillis)
            .filter { it >= cutoffMillis }
        writeRecord(
            context = context,
            userId = userId,
            announcementId = announcement.id,
            record = currentDoc.copy(
                impressionTimestamps = updatedDocTimestamps,
                lastShownAtMillis = maxOf(currentDoc.lastShownAtMillis, nowMillis),
                // Fix 167 (Round 10 L4-P3-1): stamp the monotonic clock
                // for the gap (see gapDeltaMillis).
                lastShownAtElapsedRealtime = SystemClock.elapsedRealtime(),
                // Fix 109: this version has now been seen (see recordShown).
                lastSeenVersionMillis = maxOf(currentDoc.lastSeenVersionMillis, announcement.updatedAtMillis)
            )
        )
        if (announcement.isUrgent) {
            return
        }
        recordPushSent(context, userId, nowMillis)
        }
    }

    /**
     * Round 6 Area C (P2): the still-active shown popup, shared by
     * the Home refresh and the bootstrap retry. A passive dialog
     * already on screen stays (content refreshed from the matched
     * candidate) while it is still active, in-window, in-audience
     * and not acted on — frequency caps must not clear a popup the
     * user is looking at, and a non-urgent candidate must not
     * replace it. Only a newer URGENT candidate preempts
     * ([hasNewerUrgentCandidate], judged by the caller with
     * isEligibleToShow). The bootstrap retry lacked this entirely:
     * its selectNextEligibleAnnouncement returned null for the
     * already-shown version (or a different item) and the retry
     * cleared/replaced the on-screen popup. A paused matched copy
     * never stays — pause retracts.
     */
    fun stillActiveShownCandidate(
        shown: AnnouncementItem?,
        candidates: List<AnnouncementItem>,
        nowMillis: Long,
        audienceContext: AnnouncementAudienceContext?,
        hasNewerUrgentCandidate: Boolean,
        hasActedOnVersion: (AnnouncementItem) -> Boolean
    ): AnnouncementItem? {
        if (shown == null || hasNewerUrgentCandidate) return null
        val matched = candidates.firstOrNull { it.id == shown.id }
            ?: shown.takeIf { MilestoneAnnouncementManager.isMilestoneAnnouncementId(it.id) }
            ?: return null
        return matched.takeIf { candidate ->
            candidate.active &&
                nowMillis in candidate.effectiveStartAtMillis..candidate.endAtMillis &&
                isAudienceEligible(candidate, audienceContext, nowMillis) &&
                !hasActedOnVersion(candidate)
        }
    }

    fun selectNextEligibleAnnouncement(
        context: Context,
        userId: String,
        candidates: List<AnnouncementItem>,
        nowMillis: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
        globalDailyCap: Int = configuredMaxShowsPerDay,
        audienceContext: AnnouncementAudienceContext? = null
    ): AnnouncementItem? {
        return candidates
            .sortedWith(
                compareByDescending<AnnouncementItem> { it.isUrgent }
                    .thenByDescending { it.priority }
                    .thenByDescending { it.effectiveStartAtMillis }
                    .thenBy { it.id }
            )
            .firstOrNull { candidate ->
                isEligibleToShow(
                    context = context,
                    userId = userId,
                    announcement = candidate,
                    nowMillis = nowMillis,
                    zoneId = zoneId,
                    globalDailyCap = globalDailyCap,
                    audienceContext = audienceContext
                )
            }
    }

    fun recordShown(
        context: Context,
        userId: String,
        announcement: AnnouncementItem,
        nowMillis: Long = System.currentTimeMillis()
    ) {
        AnnouncementStoreLock.withLock {
        val cutoffMillis = nowMillis - SEVEN_DAYS_MILLIS

        val currentDoc = readRecord(context, userId, announcement.id)
        val updatedDocTimestamps = (currentDoc.impressionTimestamps + nowMillis)
            .filter { it >= cutoffMillis }
        writeRecord(
            context = context,
            userId = userId,
            announcementId = announcement.id,
            record = currentDoc.copy(
                impressionTimestamps = updatedDocTimestamps,
                lastShownAtMillis = maxOf(currentDoc.lastShownAtMillis, nowMillis),
                // Fix 167 (Round 10 L4-P3-1): stamp the monotonic clock
                // for the gap (see gapDeltaMillis).
                lastShownAtElapsedRealtime = SystemClock.elapsedRealtime(),
                // Fix 109: this version has now been seen — later checks
                // treat it as the current version (caps + actedOn apply
                // again until the next edit stamps a newer one).
                lastSeenVersionMillis = maxOf(currentDoc.lastSeenVersionMillis, announcement.updatedAtMillis),
                // The auto popup showed: a tray tap after this is
                // the repeat that must refuse (hasShownVersion).
                popupSeenVersionMillis = maxOf(
                    currentDoc.popupSeenVersionMillis, announcement.updatedAtMillis
                ),
                popupShownAtMillis = maxOf(currentDoc.popupShownAtMillis, nowMillis)
            )
        )
        if (announcement.isUrgent) {
            return
        }

        val currentGlobal = readGlobalRecord(context, userId)
        val updatedGlobalTimestamps = (currentGlobal.impressionTimestamps + nowMillis)
            .filter { it >= cutoffMillis }
        writeGlobalRecord(
            context = context,
            userId = userId,
            record = currentGlobal.copy(
                impressionTimestamps = updatedGlobalTimestamps,
                lastShownAtMillis = maxOf(currentGlobal.lastShownAtMillis, nowMillis),
                // Fix 167 (Round 10 L4-P3-1): stamp the monotonic clock
                // for the gap (see gapDeltaMillis).
                lastShownAtElapsedRealtime = SystemClock.elapsedRealtime()
            )
        )
        }
    }

    fun markActedOn(
        context: Context,
        userId: String,
        announcementId: String,
        // Fix 109: the version the user acted on (the item's
        // updatedAtMillis). Acting suppresses only THAT version — an edit
        // stamps a newer one, so the correction shows again. Callers must
        // pass the item's version; 0 means "unknown" and leaves the seen
        // version untouched (old records stay suppressible only until a
        // stamped version arrives).
        actedOnVersionMillis: Long = 0L,
        nowMillis: Long = System.currentTimeMillis()
    ) {
        AnnouncementStoreLock.withLock {
        if (announcementId.isBlank()) return
        val current = readRecord(context, userId, announcementId)
        val updatedTimestamps = if (current.impressionTimestamps.isEmpty()) {
            listOf(nowMillis)
        } else {
            current.impressionTimestamps
        }
        writeRecord(
            context = context,
            userId = userId,
            announcementId = announcementId,
            record = current.copy(
                impressionTimestamps = updatedTimestamps,
                actedOn = true,
                lastShownAtMillis = maxOf(current.lastShownAtMillis, nowMillis),
                // Fix 167 (Round 10 L4-P3-1): the acted-on tap advances
                // the last-shown moment, so it advances the monotonic
                // stamp too — otherwise the gap would read the older
                // show's elapsed time.
                lastShownAtElapsedRealtime = SystemClock.elapsedRealtime(),
                lastSeenVersionMillis = maxOf(current.lastSeenVersionMillis, actedOnVersionMillis),
                // Fix 113 (Round 6 P2-2): remember WHICH version was acted
                // on — the refresh clear must not kill a newer correction
                // the user has only seen, not acted on. 0 leaves the stored
                // version untouched (unknown version, same as before).
                actedOnVersionMillis = maxOf(current.actedOnVersionMillis, actedOnVersionMillis)
            )
        )
        }
    }

    /**
     * Records a dismissal: suppresses this announcement for one interval
     * (10 min), then it becomes eligible again. Only the Join/action tap
     * (markActedOn) suppresses forever. Round 1 P2: dismissing an urgent
     * announcement used to mark it actedOn, hiding it forever and
     * contradicting the documented "eligible again after 10 minutes" rule.
     */
    fun markDismissed(
        context: Context,
        userId: String,
        announcementId: String,
        nowMillis: Long = System.currentTimeMillis()
    ) {
        AnnouncementStoreLock.withLock {
        if (announcementId.isBlank()) return
        val current = readRecord(context, userId, announcementId)
        writeRecord(
            context = context,
            userId = userId,
            announcementId = announcementId,
            record = current.copy(
                dismissedAtMillis = nowMillis,
                // Fix 167 (Round 10 L4-P3-1): stamp the monotonic clock
                // for the dismiss gap (see gapDeltaMillis).
                dismissedAtElapsedRealtime = SystemClock.elapsedRealtime(),
                lastShownAtMillis = maxOf(current.lastShownAtMillis, nowMillis)
            )
        )
        }
    }

    // Fix 119 (Round 7 A-P3-8): the version-blind hasActedOn is dead —
    // every call site uses hasActedOnVersion. Deleted, not deprecated.

    /**
     * Fix 113 (Round 6 P2-2): version-aware acted-on check for the refresh
     * clear / stay-open checks. actedOn suppresses only the version acted
     * on — a correction the user has only SEEN must stay on screen. An
     * unstamped shown item (updatedAt 0) clears exactly like before, and an
     * acted-on version of 0 (unknown) never clears a stamped correction.
     */
    fun hasActedOnVersion(context: Context, userId: String, announcement: AnnouncementItem): Boolean {
        val record = readRecord(context, userId, announcement.id)
        if (!record.actedOn) return false
        val shownVersion = announcement.updatedAtMillis
        if (shownVersion <= 0L) return true
        return shownVersion <= record.actedOnVersionMillis
    }

    fun getLastGlobalShownAtMillis(context: Context, userId: String): Long {
        return readGlobalRecord(context, userId).lastShownAtMillis
    }

    fun getAnnouncementShownTimestamps(
        context: Context,
        userId: String,
        announcementId: String
    ): List<Long> {
        return readRecord(context, userId, announcementId).impressionTimestamps
    }

    // Fix 77 (Round 2, P3): one-time migration — clear cached audience
    // contexts written before vC7. On vC6 the cached lastActiveAtMillis
    // came from app-open tracking (Fix 70 v1), so a never-counter could
    // look "active" for up to one threshold after upgrading. Clearing once
    // makes the first vC7 resolution derive purely from counted days.
    fun clearCachedAudienceContextsOnce(context: Context) {
        AnnouncementStoreLock.withLock {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.safeGetBoolean("ann_audience_ctx_migrated_vc7", false)) return
        val editor = prefs.edit()
        // Round 37 Area C (F2/F3): never reap a
        // preserved corrupt copy with its slot.
        prefs.all.keys.filter {
            it.startsWith("ann_audience_ctx_") &&
                CORRUPT_RAW_SUFFIX !in it
        }.forEach { editor.remove(it) }
        editor.putBoolean("ann_audience_ctx_migrated_vc7", true)
        editor.apply()
        }
    }

    fun resetForTest(context: Context) {
        configuredMaxShowsPerDay = DEFAULT_DAILY_CAP
        AnnouncementScheduleStore.resetForTest(context)
        AnnouncementOwnerConfig.resetForTest(context)
        MilestoneAnnouncementManager.resetForTest(context)
        AnnouncementHistoryStore.resetForTest(context)
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    private data class StoredRecord(
        val impressionTimestamps: List<Long> = emptyList(),
        val actedOn: Boolean = false,
        val lastShownAtMillis: Long = 0L,
        // Round 1 P2: when the user dismissed this announcement. A dismiss
        // suppresses it for one interval (10 min), then it is eligible again
        // — unlike actedOn, which suppresses forever.
        val dismissedAtMillis: Long = 0L,
        // Fix 167 (Round 10 L4-P3-1): monotonic-clock stamps for the
        // 10-min gap (see gapDeltaMillis). 0 = written before this fix.
        val lastShownAtElapsedRealtime: Long = 0L,
        val dismissedAtElapsedRealtime: Long = 0L,
        // Fix 109: the highest updatedAt version of this announcement the
        // user has SEEN (shown or acted on). An edit stamps a newer
        // updatedAt, so the correction counts as a version never seen —
        // actedOn and the caps stop suppressing it until this version has
        // been shown once. 0 = never seen a stamped version (old records
        // and pre-fix-105 docs) → any stamped version counts as new.
        val lastSeenVersionMillis: Long = 0L,
        // Fix 113 (Round 6 P2-2): the highest updatedAt version the user
        // has ACTED on (Join tap). lastSeenVersionMillis alone cannot tell
        // "acted on v1, saw v2" apart — recordShown stamps it to v2 — so
        // the refresh clear needs the acted-on version separately. 0 =
        // acted on an unstamped/unknown version: any stamped version counts
        // as not-yet-acted-on.
        val actedOnVersionMillis: Long = 0L,
        // Owner rule (16 Dec 2026): the highest version shown as
        // a POPUP (auto popup or tray-tap direct show), and when.
        // lastSeenVersionMillis also stamps on a PUSH post, so
        // judging the tray tap by it refused every tap on a
        // pushed announcement — the popup (and its button) was
        // unreachable from the notification. The tap is refused
        // only after the popup itself already showed.
        val popupSeenVersionMillis: Long = 0L,
        val popupShownAtMillis: Long = 0L
    )

    private data class GlobalStoredRecord(
        val impressionTimestamps: List<Long> = emptyList(),
        val lastShownAtMillis: Long = 0L,
        // Fix 167 (Round 10 L4-P3-1): monotonic-clock stamp for the
        // 10-min gap (see gapDeltaMillis). 0 = written before this fix.
        val lastShownAtElapsedRealtime: Long = 0L
    )

    // Round 37 Area C (F2): present-but-corrupt is not
    // absent in the frequency store either. The three
    // record slots (per-announcement, global, push
    // global) read through safeGetString, so a corrupt
    // value read as an empty record and the next write
    // overwrote the only copy — acted-on / show-once /
    // dismissed / caps all reset and the announcement
    // re-showed. Like the C6 slots, the corrupt raw is
    // preserved aside on read, before any overwrite.
    private fun readFrequencyRaw(
        prefs: SharedPreferences,
        key: String
    ): String? {
        val rawValue = runCatching { prefs.all[key] }
            .getOrNull() ?: return null
        val raw = rawValue as? String
        if (raw == null) {
            prefs.preserveCorruptRaw(key, rawValue)
            return null
        }
        return raw
    }

    private fun readFrequencyObject(
        prefs: SharedPreferences,
        key: String,
        legacyKey: String? = null
    ): JSONObject? {
        fun parse(slot: String, raw: String?): JSONObject? {
            if (raw.isNullOrBlank()) return null
            return try {
                JSONObject(raw)
            } catch (_: Exception) {
                prefs.preserveCorruptRaw(slot, raw)
                null
            }
        }
        val currentRaw = readFrequencyRaw(prefs, key)
        val current = parse(key, currentRaw)
        if (legacyKey == null || legacyKey == key) {
            return current
        }
        val legacyRaw = readFrequencyRaw(prefs, legacyKey)
            ?: return current
        val legacy = parse(legacyKey, legacyRaw)
        if (legacy == null) {
            // Corrupt legacy preserved aside above;
            // drop the slot so it is not re-parsed
            // (and re-preserved) on every read.
            prefs.edit().remove(legacyKey).apply()
            return current
        }
        if (current == null) {
            // One-time legacy migration (F3): the old
            // ambiguous key's record moves to the
            // segmented key and the legacy slot goes.
            prefs.edit().putString(key, legacyRaw)
                .remove(legacyKey).apply()
            return legacy
        }
        // Round 43 Area C (tombstone-merge twin):
        // BOTH slots present — a write-first current
        // record orphaned the legacy record whole,
        // so its acted-on / show-once / dismissed
        // stamps reset and the announcement
        // re-showed. Merge field-wise, legacy as
        // the older side: numeric stamps take the
        // max, actedOn ORs, timestamps union
        // (bounded tail scan, newest cap kept),
        // any other legacy-only field carries over
        // (bounded key scan). Merged record lands
        // on the current key, legacy slot goes.
        val merged = current
        for (field in listOf(
            "lastShownAtMillis", "dismissedAtMillis",
            "lastSeenVersionMillis",
            "actedOnVersionMillis",
            "popupSeenVersionMillis", "popupShownAtMillis",
            "lastShownElapsedRealtime",
            "dismissedAtElapsedRealtime"
        )) {
            val best = maxOf(
                OrderedIdListStore
                    .stampValueOrZero(merged.opt(field)),
                OrderedIdListStore
                    .stampValueOrZero(legacy.opt(field))
            )
            if (best != 0L || merged.has(field)) {
                merged.put(field, best)
            }
        }
        fun actedFlag(obj: JSONObject): Boolean =
            when (val flag = obj.opt("actedOn")) {
                is Boolean -> flag
                is Number -> flag.toDouble() != 0.0
                is String -> flag.trim()
                    .lowercase(Locale.US) in
                    setOf("true", "1", "yes", "on")
                else -> false
            }
        if (actedFlag(merged) || actedFlag(legacy)) {
            merged.put("actedOn", true)
        }
        val stamps = sortedSetOf<Long>()
        for (obj in listOf(legacy, merged)) {
            val arr = obj.optJSONArray("timestamps")
                ?: continue
            val from = maxOf(
                0, arr.length() -
                    MAX_IMPRESSION_TIMESTAMPS * 10
            )
            for (i in from until arr.length()) {
                val ts = OrderedIdListStore
                    .stampValueOrZero(arr.opt(i))
                if (ts > 0L) stamps.add(ts)
            }
        }
        if (stamps.isNotEmpty()) {
            val arr = JSONArray()
            stamps.toList()
                .takeLast(MAX_IMPRESSION_TIMESTAMPS)
                .forEach { arr.put(it) }
            merged.put("timestamps", arr)
        }
        val legacyKeys = legacy.keys()
        var examined = 0
        while (legacyKeys.hasNext() && examined < 64) {
            val field = legacyKeys.next()
            examined++
            if (!merged.has(field)) {
                merged.put(field, legacy.opt(field))
            }
        }
        prefs.edit().putString(key, merged.toString())
            .remove(legacyKey).apply()
        return merged
    }

    // Round 37 Area C (F2): impression timestamps are
    // bounded on READ like the write (50), distinct,
    // and future stamps clamp to now. Before, a stored
    // list of any length returned whole, duplicates
    // each counted against the caps, and future stamps
    // counted in the rolling week forever (it >=
    // weekStart) while takeLast(50) on write retained
    // exactly those future stamps — eligibility stayed
    // blocked long after the real shows aged out.
    // Clamping (not dropping) collapses a future flood
    // to one stamp at now, like the history recordedAt
    // clamp; a legit stamp left future by a backwards
    // clock move still counts once, today.
    private fun boundedTimestamps(
        arr: JSONArray?,
        nowMillis: Long
    ): List<Long> {
        if (arr == null) return emptyList()
        val kept = sortedSetOf<Long>()
        val from = maxOf(
            0, arr.length() - MAX_IMPRESSION_TIMESTAMPS * 10
        )
        for (i in from until arr.length()) {
            val ts = OrderedIdListStore
                .stampValueOrZero(arr.opt(i))
            if (ts <= 0L) continue
            kept.add(minOf(ts, maxOf(nowMillis, 0L)))
            if (kept.size > MAX_IMPRESSION_TIMESTAMPS) {
                kept.remove(kept.first())
            }
        }
        return kept.toList()
    }

    // Round 37 Area C (F2): arrival stamps (last shown /
    // dismissed) clamp to [0, now] — a future dismissed
    // stamp sat inside the 10-min gap check forever.
    private fun boundedArrivalStamp(
        value: Long,
        nowMillis: Long
    ): Long = value.coerceIn(0L, maxOf(nowMillis, 0L))

    // Round 37 Area C (F2): version stamps (last seen /
    // acted on) are server stamps, so a small future
    // skew against the device clock is legit and must
    // keep suppressing that version (clamping it to
    // device-now would re-show the correction on every
    // refresh until the clock caught up). Past the
    // skew allowance the stamp is corrupt — a far-
    // future lastSeen suppressed every correction and
    // broke show-once permanently — and reads as
    // never-seen (0): one bounded re-show, then the
    // real stamp lands.
    private const val MAX_VERSION_SKEW_MILLIS =
        7L * 24L * 60L * 60L * 1000L

    private fun boundedVersionStamp(
        value: Long,
        nowMillis: Long
    ): Long = if (value >= 1L &&
        value <= nowMillis.coerceAtMost(
            Long.MAX_VALUE - MAX_VERSION_SKEW_MILLIS
        ) + MAX_VERSION_SKEW_MILLIS
    ) {
        value
    } else {
        0L
    }

    // Round 37 Area C (F2): monotonic stamps cannot
    // exceed the current elapsedRealtime in this boot;
    // a larger value is pre-reboot or corrupt and
    // clamps to now-elapsed (the wall delta then
    // carries the gap, as after any reboot).
    private fun boundedElapsedStamp(value: Long): Long =
        value.coerceIn(0L, SystemClock.elapsedRealtime())

    private fun readRecord(context: Context, userId: String, announcementId: String): StoredRecord {
        // Round 37 Area C (F4): no frequency slot for
        // an id past the uniform bound (mega prefs key).
        if (!OrderedIdListStore
                .isStorableAnnouncementId(announcementId)
        ) return StoredRecord()
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val obj = readFrequencyObject(
            prefs, stateKey(userId, announcementId),
            legacyStateKey(userId, announcementId)
        ) ?: return StoredRecord()
        val nowMillis = System.currentTimeMillis()
        val timestamps = boundedTimestamps(
            obj.optJSONArray("timestamps"), nowMillis
        )
        val savedLastShown = boundedArrivalStamp(
            OrderedIdListStore.stampValueOrZero(
                    obj.opt("lastShownAtMillis")
                ), nowMillis
        )
        val effectiveLastShown = maxOf(
            savedLastShown, timestamps.maxOrNull() ?: 0L
        )
        return StoredRecord(
            impressionTimestamps = timestamps,
            // A malformed actedOn (1 / "yes") read as
            // false and re-showed an acted announcement;
            // judge the flag forms like the parser does.
            actedOn = when (val flag = obj.opt("actedOn")) {
                is Boolean -> flag
                is Number -> flag.toDouble() != 0.0
                is String -> flag.trim().lowercase(Locale.US) in
                    setOf("true", "1", "yes", "on")
                else -> false
            },
            lastShownAtMillis = effectiveLastShown,
            dismissedAtMillis = boundedArrivalStamp(
                OrderedIdListStore.stampValueOrZero(
                    obj.opt("dismissedAtMillis")
                ), nowMillis
            ),
            lastSeenVersionMillis = boundedVersionStamp(
                OrderedIdListStore.stampValueOrZero(
                    obj.opt("lastSeenVersionMillis")
                ), nowMillis
            ),
            actedOnVersionMillis = boundedVersionStamp(
                OrderedIdListStore.stampValueOrZero(
                    obj.opt("actedOnVersionMillis")
                ), nowMillis
            ),
            popupSeenVersionMillis = boundedVersionStamp(
                OrderedIdListStore.stampValueOrZero(
                    obj.opt("popupSeenVersionMillis")
                ), nowMillis
            ),
            popupShownAtMillis = boundedArrivalStamp(
                OrderedIdListStore.stampValueOrZero(
                    obj.opt("popupShownAtMillis")
                ), nowMillis
            ),
            lastShownAtElapsedRealtime = boundedElapsedStamp(
                OrderedIdListStore.stampValueOrZero(
                    obj.opt("lastShownElapsedRealtime")
                )
            ),
            dismissedAtElapsedRealtime = boundedElapsedStamp(
                OrderedIdListStore.stampValueOrZero(
                    obj.opt("dismissedAtElapsedRealtime")
                )
            )
        )
    }

    private fun writeRecord(
        context: Context,
        userId: String,
        announcementId: String,
        record: StoredRecord
    ) {
        if (!OrderedIdListStore
                .isStorableAnnouncementId(announcementId)
        ) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val arr = JSONArray()
        // Round 3 Area C: bound the stored list (the newest
        // stamps are the ones caps/gaps read).
        // Round 37 Area C (F2): distinct too, like the
        // read — duplicates counted twice against caps.
        record.impressionTimestamps.sorted().distinct()
            .takeLast(MAX_IMPRESSION_TIMESTAMPS)
            .forEach { arr.put(it) }
        val obj = JSONObject().apply {
            put("timestamps", arr)
            put("actedOn", record.actedOn)
            put("lastShownAtMillis", record.lastShownAtMillis)
            put("dismissedAtMillis", record.dismissedAtMillis)
            put("lastSeenVersionMillis", record.lastSeenVersionMillis)
            put("actedOnVersionMillis", record.actedOnVersionMillis)
            put("popupSeenVersionMillis", record.popupSeenVersionMillis)
            put("popupShownAtMillis", record.popupShownAtMillis)
            put("lastShownElapsedRealtime", record.lastShownAtElapsedRealtime)
            put("dismissedAtElapsedRealtime", record.dismissedAtElapsedRealtime)
        }
        // Owner rule (16 Dec 2026): seen state persists FORAN.
        // apply() is an async disk write — process death, force
        // stop or reboot before the flush lost the show stamp
        // and the announcement repeated on the next open.
        // commit() is synchronous; these writes are one small
        // record per show/dismiss/action, never a hot loop.
        prefs.edit()
            .putString(stateKey(userId, announcementId), obj.toString())
            .commit()
        pruneFrequencyRecords(context, userId)
    }

    // Round 3 Area C: see MAX_FREQUENCY_RECORDS. Runs under the
    // store lock via every writeRecord caller.
    // Round 37 Area C (F2): the cap is PER ACCOUNT —
    // one account's records evicted another account's
    // show-once/acted records past a single global 200.
    // A generous global backstop still bounds the whole
    // store. Preserved corrupt copies (#corrupt_raw)
    // are never counted or reaped here, a corrupt
    // record evicted by the cap is preserved aside
    // first (it used to sort stalest and drop whole),
    // and staleness clamps future stamps to now (a
    // corrupt future stamp pinned its record forever
    // while legit records evicted around it).
    private const val MAX_GLOBAL_FREQUENCY_RECORDS = 1_000

    internal fun pruneFrequencyRecords(
        context: Context,
        userId: String
    ) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Round 45 Area C: ONE prefs.all snapshot —
        // staleness/preserve used to re-copy the
        // whole map per key (prefs.all[key] in a
        // loop) and evictPastCap ran the whole
        // ranking twice (own cap, then global),
        // quadratic in the record count.
        val snapshot = runCatching { prefs.all }
            .getOrDefault(emptyMap())
        val allStateKeys = snapshot.keys.filter {
            it.startsWith("ann_state_") &&
                CORRUPT_RAW_SUFFIX !in it
        }
        val ownPrefix = "ann_state_v2_" +
            userKeySegment(userId) + "_"
        val ownKeys = allStateKeys.filter {
            it.startsWith(ownPrefix)
        }
        if (ownKeys.size <= MAX_FREQUENCY_RECORDS &&
            allStateKeys.size <= MAX_GLOBAL_FREQUENCY_RECORDS
        ) return
        val nowMillis = System.currentTimeMillis()
        // Round 46 Area C: eviction rank is a
        // TIER + stamp. Known-stale (stamp at or
        // before the weekly-cap horizon) evicts
        // first, oldest first; UNKNOWN (a mega
        // raw past the 1M structural scan bound —
        // its true last stamp was never read)
        // next; known-fresh last, least fresh
        // first. Ranking an unscanned mega stale
        // evicted a fresh record past 1M chars
        // and preserve-aside never restored its
        // eligibility (caps/acted/show-once
        // forgotten, announcement re-shown);
        // ranking it fresh would let corrupt mega
        // records crowd out real recent ones.
        // Unknown between stale and fresh is the
        // honest bounded judge.
        fun rankOf(stamp: Long): Pair<Int, Long> =
            (if (stamp <= nowMillis -
                    7L * 24L * 60L * 60L * 1000L
                ) {
                    0
                } else {
                    2
                }) to stamp
        fun staleness(
            rawValue: Any?
        ): Pair<Int, Long> {
            val raw = rawValue as? String
                ?: return 0 to 0L
            // Round 44 Area C (F7): a legit record is
            // small (50 stamps + flags); a mega raw
            // ranks stalest without a whole parse.
            // Round 45 Area C: that evicted a VALID
            // mega record carrying a fresh stamp
            // (extra fields past 8_192 chars) ahead
            // of genuinely stale small records, and
            // preserveIfCorrupt then parsed the mega
            // raw whole only to preserve nothing
            // (valid = unpreserved eviction). A mega
            // raw now ranks by a bounded structural
            // stamp scan (depth-1 fields only, ASCII
            // digits, string stamps coerced — see
            // boundedJsonFieldStampMax, last-
            // occurrence/scalar semantics like the
            // parse — a duplicate or array-wrapped
            // fake-fresh stamp no longer ranks).
            // Past the 1M scan bound the record is
            // UNKNOWN tier (above), never stale;
            // if it still evicts, preserve-aside
            // runs first (below).
            if (raw.length > 8_192) {
                if (raw.length > 1_000_000) {
                    return 1 to 0L
                }
                val stamps = OrderedIdListStore
                    .boundedJsonFieldStampMax(
                        raw,
                        setOf(
                            "lastShownAtMillis",
                            "dismissedAtMillis",
                            "lastSeenVersionMillis",
                            "actedOnVersionMillis",
                            "timestamps"
                        ),
                        fieldDepth = 1,
                        maxScanChars = 1_000_000,
                        arrayStampFields = setOf(
                            "timestamps"
                        )
                    )
                return rankOf(
                    stamps.values.maxOfOrNull {
                        it.coerceIn(0L, nowMillis)
                    } ?: 0L
                )
            }
            val obj = try {
                JSONObject(raw)
            } catch (_: Exception) {
                return 0 to 0L
            }
            // Round 4 Area C (P3): a show-once/acted-on record
            // written before the show stamp existed may carry
            // only its version stamps — count those as activity
            // too, or the records that must never be forgotten
            // (show-once shown, acted-on) evict first.
            val stamps = listOf(
                OrderedIdListStore.stampValueOrZero(
                    obj.opt("lastShownAtMillis")
                ),
                OrderedIdListStore.stampValueOrZero(
                    obj.opt("dismissedAtMillis")
                ),
                OrderedIdListStore.stampValueOrZero(
                    obj.opt("lastSeenVersionMillis")
                ),
                OrderedIdListStore.stampValueOrZero(
                    obj.opt("actedOnVersionMillis")
                )
            ) + (obj.optJSONArray("timestamps")?.let { arr ->
                // Stored sorted (write cap 50); scan the
                // tail only, never a corrupt mega-array.
                (maxOf(0, arr.length() - MAX_IMPRESSION_TIMESTAMPS)
                    until arr.length())
                    .map {
                    OrderedIdListStore
                        .stampValueOrZero(arr.opt(it))
                }
            } ?: emptyList())
            return rankOf(
                stamps.maxOfOrNull {
                    it.coerceIn(0L, nowMillis)
                } ?: 0L
            )
        }
        // Preserve before eviction, honestly: a
        // corrupt small raw, any mega raw (valid or
        // corrupt — judged without a whole parse),
        // and any non-string raw are preserved
        // aside; only a small VALID record evicts
        // unpreserved, which is the cap working as
        // designed.
        fun preserveBeforeEvict(key: String) {
            val rawValue = snapshot[key] ?: return
            val preserve = when (rawValue) {
                is String -> rawValue.isNotBlank() && (
                    rawValue.length > 8_192 || try {
                        JSONObject(rawValue)
                        false
                    } catch (_: Exception) {
                        true
                    }
                    )
                else -> true
            }
            if (preserve) {
                prefs.preserveCorruptRaw(key, rawValue)
            }
        }
        // Rank ONCE: recency priority, key as the
        // deterministic tiebreak (equal staleness
        // evicts in key order — the Round 44 test
        // asserted the wrong survivor of exactly
        // this tiebreak). Both caps draw victims
        // from the same ranked list.
        val ranked = allStateKeys
            .map { it to staleness(snapshot[it]) }
            .sortedWith(
                compareBy<Pair<String, Pair<Int, Long>>> {
                    it.second.first
                }.thenBy { it.second.second }
                    .thenBy { it.first }
            )
            .map { it.first }
        val editor = prefs.edit()
        val evicted = mutableSetOf<String>()
        fun evictPastCap(keys: List<String>, cap: Int) {
            if (keys.size <= cap) return
            val excess = keys.size - cap
            val keySet = keys.toSet()
            var taken = 0
            for (key in ranked) {
                if (taken >= excess) break
                if (key in keySet && key !in evicted) {
                    preserveBeforeEvict(key)
                    editor.remove(key)
                    evicted.add(key)
                    taken++
                }
            }
        }
        evictPastCap(ownKeys, MAX_FREQUENCY_RECORDS)
        evictPastCap(
            allStateKeys.filter { it !in evicted },
            MAX_GLOBAL_FREQUENCY_RECORDS
        )
        editor.apply()
    }

    private fun readGlobalRecord(context: Context, userId: String): GlobalStoredRecord {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val obj = readFrequencyObject(
            prefs, globalStateKey(userId),
            legacyUserKey("ann_global_", userId)
        ) ?: return GlobalStoredRecord()
        val nowMillis = System.currentTimeMillis()
        val timestamps = boundedTimestamps(
            obj.optJSONArray("timestamps"), nowMillis
        )
        val savedLastShown = boundedArrivalStamp(
            OrderedIdListStore.stampValueOrZero(
                    obj.opt("lastShownAtMillis")
                ), nowMillis
        )
        val effectiveLastShown = maxOf(
            savedLastShown, timestamps.maxOrNull() ?: 0L
        )
        return GlobalStoredRecord(
            impressionTimestamps = timestamps,
            lastShownAtMillis = effectiveLastShown,
            lastShownAtElapsedRealtime = boundedElapsedStamp(
                OrderedIdListStore.stampValueOrZero(
                    obj.opt("lastShownElapsedRealtime")
                )
            )
        )
    }

    private fun writeGlobalRecord(
        context: Context,
        userId: String,
        record: GlobalStoredRecord
    ) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val arr = JSONArray()
        record.impressionTimestamps.sorted().distinct()
            .takeLast(MAX_IMPRESSION_TIMESTAMPS)
            .forEach { arr.put(it) }
        val obj = JSONObject().apply {
            put("timestamps", arr)
            put("lastShownAtMillis", record.lastShownAtMillis)
            put("lastShownElapsedRealtime", record.lastShownAtElapsedRealtime)
        }
        // Synchronous like writeRecord — see there.
        prefs.edit()
            .putString(globalStateKey(userId), obj.toString())
            .commit()
    }

    private fun readPushGlobalRecord(context: Context, userId: String): GlobalStoredRecord {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val obj = readFrequencyObject(
            prefs, pushGlobalStateKey(userId),
            legacyUserKey("ann_push_global_", userId)
        ) ?: return GlobalStoredRecord()
        val nowMillis = System.currentTimeMillis()
        val timestamps = boundedTimestamps(
            obj.optJSONArray("timestamps"), nowMillis
        )
        val savedLastShown = boundedArrivalStamp(
            OrderedIdListStore.stampValueOrZero(
                    obj.opt("lastShownAtMillis")
                ), nowMillis
        )
        val effectiveLastShown = maxOf(
            savedLastShown, timestamps.maxOrNull() ?: 0L
        )
        return GlobalStoredRecord(
            impressionTimestamps = timestamps,
            lastShownAtMillis = effectiveLastShown,
            lastShownAtElapsedRealtime = boundedElapsedStamp(
                OrderedIdListStore.stampValueOrZero(
                    obj.opt("lastShownElapsedRealtime")
                )
            )
        )
    }

    private fun writePushGlobalRecord(
        context: Context,
        userId: String,
        record: GlobalStoredRecord
    ) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val arr = JSONArray()
        record.impressionTimestamps.sorted().distinct()
            .takeLast(MAX_IMPRESSION_TIMESTAMPS)
            .forEach { arr.put(it) }
        val obj = JSONObject().apply {
            put("timestamps", arr)
            put("lastShownAtMillis", record.lastShownAtMillis)
            put("lastShownElapsedRealtime", record.lastShownAtElapsedRealtime)
        }
        // Synchronous like writeRecord — see there.
        prefs.edit()
            .putString(pushGlobalStateKey(userId), obj.toString())
            .commit()
    }
}
