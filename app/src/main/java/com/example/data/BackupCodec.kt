package com.example.data

import com.example.MAX_NAME_STRIP_WINDOW_CHARS
import com.example.boundedStrippedNameCore
import com.example.capErrorDetailText
import com.example.saturatingAddLong
import com.example.firstSpeakableNameIndex
import com.example.hasSpeakableNameFrom
import com.example.data.local.CustomCounterEntity
import com.example.data.local.DailyCountEntity
import com.example.data.local.UserProfileEntity
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.time.LocalDate
import java.time.format.DateTimeParseException

data class BackupCustomCounter(
    val id: String,
    val name: String,
    val targetCount: Long,
    val currentCount: Long,
    // Round 3 Area A P1-2: the counter's sync baseline + edit time at
    // export, so restore can tell already-synced count from unsynced
    // taps instead of re-pushing the whole restored count as a delta.
    // -1 / 0 = old backup without them.
    val lastSyncedCount: Long = -1L,
    val updatedAtMillis: Long = 0L
)

data class BackupPayload(
    val displayName: String?,
    val dailyTarget: Int?,
    val reminder1Hour: Int?,
    val reminder1Minute: Int?,
    val reminder2Hour: Int?,
    val reminder2Minute: Int?,
    val remindersEnabled: Boolean?,
    val startedAtMillis: Long? = null,
    val days: List<Pair<String, Long>>,
    val customCounters: List<BackupCustomCounter>,
    val themeMode: String? = null,
    val droppedDays: Int = 0,
    val droppedCounters: Int = 0,
    val dayUpdatedAtMillis: Map<String, Long> = emptyMap(),
    // R4-C9: the daily target in force on each day, so a restore keeps each day's own target.
    val dayDailyTargets: Map<String, Int> = emptyMap(),
    // Round 1 P1-3: groups ride along as raw JSON (GroupItem encode/decode
    // lives in GroupRepository, so this codec stays free of the groups
    // package). Absent in old backups — decode tolerates that.
    val groups: List<JSONObject> = emptyList(),
    val droppedGroups: Int = 0,
    // Fix 322 Step 7: the group's own daily ledger (groupId -> dateKey ->
    // count) — without it a backup restore brought the groups back but
    // their history was empty. Absent in old backups — decode tolerates
    // that.
    val groupDailyLedger: Map<String, Map<String, Long>> = emptyMap(),
    val droppedLedgerDays: Int = 0,
    // Round 3 Area A P1-2: when the backup was exported (0 = old
    // backup). Restore uses it with each row's updatedAt/baseline to
    // avoid double-pushing a count already in the cloud.
    val exportedAtMillis: Long = 0L,
    // Round 3 Area A P1-2: per-day sync baseline at export (-1/absent
    // = old backup).
    val dayLastSyncedCounts: Map<String, Long> = emptyMap(),
    // Round 6 Area A P2: profile per-field edit stamps at export
    // (0 = old backup). Restore applies a backup profile field
    // only when it is not older than the local field's stamp, so
    // a stale backup cannot revert a newer name/plan/reminders.
    val displayNameUpdatedAtMillis: Long = 0L,
    val dailyTargetUpdatedAtMillis: Long = 0L,
    val remindersUpdatedAtMillis: Long = 0L,
    val themeUpdatedAtMillis: Long = 0L,
    // Round 13 Area A P3-9: profile fields dropped as
    // invalid (e.g. an over-long display name) — counted in
    // the restore skipped total instead of silently
    // truncated.
    val droppedProfileFields: Int = 0
)

object BackupCodec {
    private val dateRegex = Regex("^\\d{4}-\\d{2}-\\d{2}$")
    private val idRegex = Regex("^[a-zA-Z0-9_\\-]+$")

    // Round 1 Area A: decode bounds mirror the caps the app itself
    // enforces when writing (Daos / DuroodRepository coerce counts and
    // custom targets to 100M). A backup entry beyond them cannot have
    // come from the app, so it is dropped (and counted as skipped)
    // instead of restoring a poisoned total.
    private const val MAX_COUNT = 100_000_000L
    private const val MAX_DISPLAY_NAME_LENGTH = 80
    // Round 2 Area A P3-9: ids are UUIDs (36 chars) or group ids of
    // the same shape — an unbounded id in a crafted backup bloats
    // Room/prefs keys forever. Cap well above any real id.
    private const val MAX_ID_LENGTH = 128
    // Round 2 Area A P3-9: ancient dates (year 0001 etc.) poisoned
    // started-date/streak maths. Nothing in this app predates 2000.
    private val MIN_DATE: LocalDate = LocalDate.of(2000, 1, 1)
    internal const val MIN_DATE_KEY = "2000-01-01"
    internal const val MIN_MILLIS = 946_684_800_000L // 2000-01-01T00:00Z
    // Round 4 Area A P2: future-timestamp allowance aligned with the
    // cloud bound (DuroodRepository.boundedCloudMillis, +7 days). A
    // row stamped by a clock-ahead device (or pulled from cloud with
    // such a stamp) used to make EXPORT fail outright, and decode
    // dropped the stamp so the round-trip gate failed too.
    const val FUTURE_MILLIS_ALLOWANCE = 7L * 24L * 60L * 60L * 1000L
    // Round 4 Area A P3: date-key allowance aligned with the cloud
    // bound (+2 days) — a backup exported in a timezone ahead of the
    // restoring phone carries "tomorrow" as a legitimate day; the old
    // strict <= today dropped it (and failed export on that phone).
    const val FUTURE_DATE_ALLOWANCE_DAYS = 2L

    // Round 60 Area A F1: the 2100 ceiling the
    // heal/badge judges already cap at. A wall
    // clock near Long.MAX saturated the bound
    // to Long.MAX, so a Long.MAX stamp read
    // ALLOWED here (and plausible on the
    // display/sync/global judges) and crashed
    // Instant.ofEpochMilli downstream.
    internal const val MAX_PLAUSIBLE_MILLIS =
        4_102_444_800_000L // 2100-01-01 UTC

    internal fun maxAllowedMillis(nowMillis: Long = System.currentTimeMillis()): Long =
        // Round 57 Area A F7: saturate — a
        // now near Long.MAX wrapped the bound
        // negative and refused every stamp.
        // Round 60 Area A F1: cap at the 2100
        // ceiling on top of the saturate.
        minOf(
            saturatingAddLong(
                nowMillis, FUTURE_MILLIS_ALLOWANCE
            ),
            MAX_PLAUSIBLE_MILLIS
        )

    internal fun isAllowedMillis(millis: Long, nowMillis: Long = System.currentTimeMillis()): Boolean =
        millis in MIN_MILLIS..maxAllowedMillis(nowMillis)
    // Round 2 Area A P2-8: restore reads are capped — a multi-GB
    // "backup" picked by mistake OOM-crashed the restore.
    const val MAX_BACKUP_BYTES = 16 * 1024 * 1024
    // Round 3 Area A P3: entry-count caps. The byte cap alone let a
    // crafted file carry ~a million tiny entries — decode/restore
    // then churned Room for minutes. Caps sit far above real use
    // (100 years of days, 1k counters/groups).
    const val MAX_BACKUP_DAYS = 36_600
    const val MAX_BACKUP_COUNTERS = 1_000
    const val MAX_BACKUP_GROUPS = 1_000
    const val MAX_BACKUP_LEDGER_GROUPS = 1_000
    const val MAX_BACKUP_LEDGER_DAYS_PER_GROUP = 36_600

    // Round 29 Area A F3: the backup format this build
    // writes and can read. Encode has always stamped
    // app="1 Crore" + a version (1 in the first builds,
    // 2 now); decode ignored both, so a future v3 file —
    // or a foreign app's JSON that happens to carry
    // dailyCounts — restored partially and silently.
    // Fail closed instead: a newer version is refused
    // with an update prompt, a foreign app tag is
    // refused outright. A MISSING version/app (very old
    // or hand-carried backups) still restores when the
    // structure is valid, as before.
    const val BACKUP_APP_NAME = "1 Crore"
    const val BACKUP_FORMAT_VERSION = 2
    const val NEWER_BACKUP_MESSAGE =
        "This backup was made by a newer version of 1 Crore. " +
            "Please update the app and try again."
    const val FOREIGN_BACKUP_MESSAGE =
        "This backup file is not from 1 Crore — nothing was restored."

    // Round 46 Area A F2: internal — the DAO heal
    // judges and the push isolation judge a local
    // row's identity with the SAME rules encode /
    // decode / Firestore enforce, instead of each
    // path discovering the refusal separately.
    internal fun isValidId(id: String): Boolean =
        id.length in 1..MAX_ID_LENGTH && idRegex.matches(id)

    /**
     * Round 40 Area A F5: bounded non-whitespace span
     * judge. A backup field can be 16 MB; decode used
     * to trim()/parse the whole field before any
     * length check rejected it (mega-digit toLong /
     * toDouble, mega trim copies, isNotBlank scans).
     * Here the span between the first and last
     * non-whitespace char is judged WITHOUT copying:
     * span past [maxSpanChars] returns null (the
     * caller rejects/drops the field or entry exactly
     * as an over-cap trimmed value was dropped
     * before), and a padded-but-valid field returns
     * only its bounded span, so padded values that
     * restored before still restore. All-whitespace
     * returns "". The scan allocates nothing and
     * stops as soon as the span is provably over cap.
     * Pure for tests.
     */
    internal fun boundedTrimmedSpan(
        raw: String,
        maxSpanChars: Int
    ): String? {
        // Round 43 Area C: ends-only scan — the
        // whole-string walk crossed a mega middle
        // (and mega trailing padding) char by char
        // even when the span was provably over cap
        // from its ends. Same result, bounded by
        // the two padding runs; no copy until the
        // span is judged within cap.
        // Round 63 Area A F5: Unicode-space
        // padding (NBSP / narrow NBSP /
        // ideographic space — Char
        // .isWhitespace misses them) crosses
        // like ASCII padding: a backup date /
        // id / app tag / integer padded with
        // NBSP kept it in the span and
        // rejected whole (the date/id/tag
        // judges and the grouped-integer
        // parse all read this span).
        // Round 64 Area A F7: figure
        // space (U+2007, non-breaking so
        // Char.isWhitespace misses it)
        // plus Cf / Mn / tag invisibles
        // pad like NBSP — a date / id /
        // app tag / integer padded with
        // them kept the padding in the
        // span and rejected whole. The
        // scan is code-point based so a
        // tag surrogate pair crosses
        // whole; internal marks (airaab
        // on a base inside the span) are
        // untouched.
        fun isPadding(cp: Int): Boolean {
            val type = Character.getType(cp)
            return Character.isWhitespace(cp) ||
                Character.isSpaceChar(cp) ||
                type == Character.FORMAT.toInt() ||
                type ==
                Character.NON_SPACING_MARK.toInt() ||
                cp in 0xE0000..0xE0FFF
        }
        var first = 0
        while (first < raw.length) {
            val cp = Character.codePointAt(raw, first)
            if (!isPadding(cp)) break
            first += Character.charCount(cp)
        }
        if (first >= raw.length) return ""
        var last = raw.length
        while (last > first) {
            val cp = Character.codePointBefore(raw, last)
            if (!isPadding(cp)) break
            // A trailing Mn run riding a
            // LETTER base is airaab, not
            // padding — never strip it
            // (an Arabic word ending in
            // tanwin keeps its mark).
            // Cluster A fix: a mark after
            // a DIGIT (date "2026-12-01",
            // id "abc-1") rides no base —
            // airaab never sits on a digit —
            // so it crosses as padding like
            // an orphan Mn run.
            if (Character.getType(cp) ==
                Character.NON_SPACING_MARK.toInt()
            ) {
                var before = last -
                    Character.charCount(cp)
                var ridesBase = false
                while (before > first) {
                    val prevCp = Character
                        .codePointBefore(raw, before)
                    if (Character.getType(prevCp) !=
                        Character
                            .NON_SPACING_MARK.toInt()
                    ) {
                        ridesBase = Character
                            .isLetter(prevCp)
                        break
                    }
                    before -= Character
                        .charCount(prevCp)
                }
                if (ridesBase) break
            }
            last -= Character.charCount(cp)
        }
        if (last - first > maxSpanChars) return null
        return raw.substring(first, last)
    }

    /**
     * Round 59 Area A F2: ONE Nd-digit normalise
     * for every numeric judge (global total,
     * backup boundedLong, cloud salvage,
     * milestone false). Code-point loop, Nd
     * (DECIMAL_DIGIT_NUMBER) ONLY — a No
     * superscript (\u00B2 / \u2070) is NOT a
     * count digit and rides through unchanged
     * for the ASCII parse to reject, exactly
     * like a letter. The Arabic decimal
     * separator U+066B folds to '.' and the
     * Arabic thousands separator U+066C to
     * ',' so each judge's existing ASCII
     * separator / fractional handling applies
     * identically. Callers span-cap first.
     * Pure for tests.
     */
    internal fun normalizeNdDigits(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            when {
                Character.getType(cp) ==
                    Character.DECIMAL_DIGIT_NUMBER.toInt() ->
                    out.append(
                        '0' + Character.digit(cp, 10)
                    )
                cp == 0x066B -> out.append('.')
                cp == 0x066C -> out.append(',')
                else -> out.appendCodePoint(cp)
            }
            i += Character.charCount(cp)
        }
        return out.toString()
    }

    /**
     * Round 60 Area A F5: ONE grouped-integer
     * judge for every numeric string parse
     * (backup boundedLong, global total, cloud
     * salvage, milestone false). The old
     * replace(",", "") invented a value from
     * malformed grouping — ",100", "100,",
     * "1,,000" and "-,100" all read as real
     * counts. A grouping separator now counts
     * ONLY singly between two digits; the
     * legit separators are comma, apostrophe
     * (ASCII + U+2019), space, NBSP / narrow
     * NBSP, underscore and fullwidth comma
     * (U+066C already folds to comma in
     * [normalizeNdDigits]). Input is the
     * Nd-normalised, span-trimmed text; an
     * optional leading sign stays. Returns
     * the sign+digits text, or null when the
     * grouping is malformed or any other
     * character rides along. Pure.
     *
     * Round 61 Area A F4: group SIZES judge
     * too — "1,5" / "12,34" (a decimal comma
     * paste) read as the invented counts 15 /
     * 1234 because any singly-between-digits
     * separator dropped. A grouped value now
     * reads only as western grouping (first
     * group 1-3, every later group exactly 3)
     * or lakh grouping (last group 3, middle
     * groups exactly 2, first 1-2 — "1,00,000"
     * / "1,00,00,000" stay real). Thin space
     * (U+2009), tab and the Arabic thousands
     * separator U+066C itself (the integer
     * FIELD path never folds it) join the
     * separator class.
     */
    internal fun stripGroupingSeparatorsOrNull(
        normalized: String
    ): String? {
        if (normalized.isEmpty()) return null
        val out = StringBuilder(normalized.length)
        var i = 0
        if (normalized[0] == '+' || normalized[0] == '-') {
            out.append(normalized[0])
            i = 1
            if (i >= normalized.length) return null
        }
        var prevDigit = false
        var prevSeparator = false
        // Round 61 Area A F4: digit-run lengths
        // per group, judged at the end (western
        // or lakh shape, see above). A plain
        // ungrouped number is one run of any
        // length and always reads.
        val groupLengths = mutableListOf<Int>()
        var runLength = 0
        while (i < normalized.length) {
            val ch = normalized[i]
            when {
                ch in '0'..'9' -> {
                    out.append(ch)
                    runLength++
                    prevDigit = true
                    prevSeparator = false
                }
                ch == ',' || ch == '\'' ||
                    ch == '\u2019' || ch == ' ' ||
                    ch == '\u00A0' || ch == '\u202F' ||
                    ch == '_' || ch == '\uFF0C' ||
                    ch == '\t' || ch == '\u2009' ||
                    ch == '\u066C' ||
                    // Round 62 Area A F6: em/en/
                    // ogham/ideographic and the
                    // remaining Unicode spaces,
                    // the fullwidth apostrophe
                    // and the Arabic comma group
                    // like their ASCII twins —
                    // "1\u2003000" / "1\u1680000" /
                    // "1\uFF07000" / "1\u060C000"
                    // rejected whole. Group-size
                    // validation above still
                    // refuses a decimal comma.
                    ch == '\uFF07' || ch == '\u060C' ||
                    // Round 63 Area A F5: modifier
                    // apostrophe / left quote /
                    // fullwidth underscore / prime
                    // / modifier prime group like
                    // the apostrophe / underscore
                    // twins — "1\u02BC000" /
                    // "1\uFF3F000" rejected whole.
                    // Group-size validation still
                    // refuses a decimal shape.
                    ch == '\u02BC' || ch == '\u2018' ||
                    ch == '\uFF3F' || ch == '\u2032' ||
                    ch == '\u02B9' ||
                    // Round 64 Area A F7: dot /
                    // middot / bullet / double
                    // prime / low line / wavy
                    // low line group like the
                    // comma — "1.000" / "1\u00B7000"
                    // rejected whole. Group-
                    // size validation still
                    // refuses a decimal shape
                    // ("1.5" / "1\u00B75").
                    ch == '.' || ch == '\u00B7' ||
                    ch == '\u2022' ||
                    ch == '\u2033' ||
                    ch == '\u2017' ||
                    ch == '\uFE4D' ||
                    ch == '\u1680' ||
                    ch in '\u2000'..'\u200A' ||
                    ch == '\u205F' ||
                    ch == '\u3000' -> {
                    // Singly between digits only:
                    // a leading / trailing / doubled
                    // separator, or one right after
                    // the sign, is malformed.
                    if (!prevDigit || prevSeparator) {
                        return null
                    }
                    groupLengths += runLength
                    runLength = 0
                    prevDigit = false
                    prevSeparator = true
                }
                else -> return null
            }
            i++
        }
        if (prevSeparator || !prevDigit) return null
        if (groupLengths.isNotEmpty()) {
            groupLengths += runLength
            val western =
                groupLengths.first() in 1..3 &&
                    groupLengths.drop(1)
                        .all { it == 3 }
            val lakh =
                groupLengths.first() in 1..2 &&
                    groupLengths.last() == 3 &&
                    groupLengths.drop(1).dropLast(1)
                        .all { it == 2 }
            if (!western && !lakh) return null
        }
        return out.toString()
    }

    /** [stripGroupingSeparatorsOrNull] then
     *  parse; null on malformed grouping. Pure. */
    internal fun parseGroupedLongOrNull(
        normalized: String
    ): Long? =
        stripGroupingSeparatorsOrNull(normalized)
            ?.toLongOrNull()

    /**
     * Round 55 Area A F2: backup NAME span. The
     * plain span accepted a Cn/Cf/RLO-only name as
     * a real profile/counter name (non-blank,
     * within cap) on decode, and encode wrote an
     * embedded-RLO name verbatim. Name spans route
     * through the ONE invisible-name strip: an
     * invisible-only name reads absent (null —
     * decode drops+counts it, encode refuses it
     * loudly like a blank name), embedded
     * invisibles strip, internal Urdu ZWNJ stays.
     * Over-cap span still reads null (dropped,
     * never truncated). Pure for tests.
     */
    internal fun boundedBackupNameSpan(
        raw: String
    ): String? {
        // Round 56 Area A F4: strip the bounded
        // larger window FIRST, then judge the 80
        // cap on the stripped core — the old
        // span-first judge refused/dropped a real
        // short name carrying >80 chars of embedded
        // invisibles. Over-cap stripped core still
        // reads null (dropped/refused, never
        // truncated into an alias), and a window
        // cut with more speakable text past it
        // reads null too instead of silently
        // keeping the truncated prefix.
        val first = firstSpeakableNameIndex(
            raw, MAX_NAME_STRIP_WINDOW_CHARS
        )
        if (first < 0) return null
        val core = boundedStrippedNameCore(raw)
            ?: return null
        if (core.length > MAX_DISPLAY_NAME_LENGTH) {
            return null
        }
        val windowEnd = first + MAX_NAME_STRIP_WINDOW_CHARS
        if (windowEnd < raw.length &&
            hasSpeakableNameFrom(raw, windowEnd)
        ) {
            return null
        }
        return core.takeIf { it.isNotEmpty() }
    }

    // F5: numeric-string span cap — sign + 19 digits
    // is the longest real value; 32 leaves room for
    // leading zeros without parsing mega digits.
    private const val MAX_NUMERIC_SPAN_CHARS = 32

    /**
     * Round 30 Area A F5 (P3): strip a leading UTF-8
     * BOM (U+FEFF). A valid backup re-saved by an
     * editor that writes a BOM was refused as
     * "Invalid backup file" — org.json does not skip
     * U+FEFF. One shared strip point for the bounded
     * read, decode and the round-trip gate; a BOM
     * after leading whitespace (JSONObject skips the
     * whitespace, then chokes) is stripped too.
     * Anything else is left exactly as-is for the
     * parser to judge. Pure for tests.
     */
    internal fun stripLeadingBom(text: String): String {
        val firstContent = text.indexOfFirst {
            it != '\uFEFF' && it != ' ' && it != '\t' &&
                it != '\n' && it != '\r'
        }
        if (firstContent <= 0) {
            // No leading run, or nothing but BOM /
            // whitespace — either way there is no BOM
            // hiding before content to strip... except
            // a text that is only BOMs, which the
            // parser refuses either way.
            return if (firstContent == 0) {
                text
            } else {
                text.replace("\uFEFF", "")
            }
        }
        return text.substring(0, firstContent)
            .replace("\uFEFF", "") +
            text.substring(firstContent)
    }

    /**
     * Round 32 Area A F7: backup text encoding from
     * the BOM, sniffed UTF-32 BEFORE UTF-16 — the
     * UTF-32LE BOM (FF FE 00 00) starts with the
     * UTF-16LE BOM, so the old two-byte sniff decoded
     * it as UTF-16LE and the NULs got the backup
     * refused. Pure for tests.
     */
    internal enum class BackupTextEncoding(
        val charsetName: String,
        val rawBytesPerChar: Int
    ) {
        UTF_8("UTF-8", 1),
        UTF_16LE("UTF-16LE", 2),
        UTF_16BE("UTF-16BE", 2),
        UTF_32LE("UTF-32LE", 4),
        UTF_32BE("UTF-32BE", 4)
    }

    internal fun sniffBackupEncoding(
        head: ByteArray
    ): BackupTextEncoding {
        fun b(i: Int): Int =
            if (i < head.size) head[i].toInt() and 0xFF
            else -1
        return when {
            // UTF-32 first: FF FE 00 00 / 00 00 FE FF.
            b(0) == 0xFF && b(1) == 0xFE &&
                b(2) == 0x00 && b(3) == 0x00 ->
                BackupTextEncoding.UTF_32LE
            b(0) == 0x00 && b(1) == 0x00 &&
                b(2) == 0xFE && b(3) == 0xFF ->
                BackupTextEncoding.UTF_32BE
            b(0) == 0xFF && b(1) == 0xFE ->
                BackupTextEncoding.UTF_16LE
            b(0) == 0xFE && b(1) == 0xFF ->
                BackupTextEncoding.UTF_16BE
            else -> BackupTextEncoding.UTF_8
        }
    }

    /** UTF-8 byte length of [text], no allocation. */
    internal fun utf8Length(text: String): Long {
        var total = 0L
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            total += when {
                ch.code < 0x80 -> 1L
                ch.code < 0x800 -> 2L
                ch.isHighSurrogate() &&
                    i + 1 < text.length &&
                    text[i + 1].isLowSurrogate() -> {
                    i++
                    4L
                }
                else -> 3L
            }
            i++
        }
        return total
    }

    // Round 33 Area A F8: a stream whose read()
    // returns 0 for a non-empty buffer (broken
    // provider) looped forever in the head peek and
    // the body read. Bounded retries, then fail.
    internal const val MAX_ZERO_READS = 100

    /**
     * Round 2 Area A P2-8: read a backup stream fully but bounded.
     * Throws IllegalStateException with a user-readable message when
     * the file is over [MAX_BACKUP_BYTES] instead of reading it all
     * into memory.
     */
    fun readBackupTextBounded(input: InputStream): String {
        // Round 32 Area A F7: peek the BOM first so the
        // raw cap follows the encoding. The cap counts
        // the DECODED (UTF-8-equivalent) size — a ~10 MB
        // backup re-saved as UTF-16 is ~20 MB raw and
        // the old 16 MB raw cap refused it. Raw reads
        // stay hard-bounded at MAX_BACKUP_BYTES x
        // bytes-per-char (16/32/64 MB), so a crafted
        // file still cannot balloon memory.
        val head = ByteArray(4)
        var headSize = 0
        var zeroReads = 0
        while (headSize < head.size) {
            val read = input.read(
                head, headSize, head.size - headSize
            )
            if (read < 0) break
            if (read == 0) {
                // Round 33 Area A F8: zero-read guard.
                if (++zeroReads > MAX_ZERO_READS) {
                    throw IllegalStateException(
                        "Could not read the selected file."
                    )
                }
                continue
            }
            zeroReads = 0
            headSize += read
        }
        val encoding = sniffBackupEncoding(
            head.copyOf(headSize)
        )
        val rawCap = MAX_BACKUP_BYTES.toLong() *
            encoding.rawBytesPerChar
        // Round 33 Area A F8: stream-decode instead of
        // buffering the whole raw file (64 MB for
        // UTF-32) + a toByteArray copy + the decoded
        // String all live at once (~160 MB peak), with
        // the decoded-size check only AFTER all of it.
        // The decoder reads through a counting,
        // zero-read-guarded stream; decoded size is
        // checked per chunk while reading, so an
        // over-cap file is refused before it is fully
        // materialised and no raw copy is retained.
        val guarded = ZeroReadGuardInputStream(
            input, rawCap - headSize
        )
        val combined = java.io.SequenceInputStream(
            java.io.ByteArrayInputStream(
                head, 0, headSize
            ),
            guarded
        )
        val reader = java.io.BufferedReader(
            java.io.InputStreamReader(
                combined,
                java.nio.charset.Charset.forName(
                    encoding.charsetName
                )
            )
        )
        val builder = StringBuilder()
        val chunk = CharArray(8192)
        var decodedUtf8Bytes = 0L
        // A surrogate pair split across chunks counts
        // 4 UTF-8 bytes once, not 3+3.
        var pendingHighSurrogate = false
        var zeroChunkReads = 0
        while (true) {
            val read = reader.read(chunk)
            if (read < 0) break
            if (read == 0) {
                if (++zeroChunkReads > MAX_ZERO_READS) {
                    throw IllegalStateException(
                        "Could not read the selected file."
                    )
                }
                continue
            }
            zeroChunkReads = 0
            var i = 0
            if (pendingHighSurrogate) {
                decodedUtf8Bytes +=
                    if (chunk[0].isLowSurrogate()) {
                        i = 1
                        4L
                    } else {
                        3L
                    }
                pendingHighSurrogate = false
            }
            while (i < read) {
                val ch = chunk[i]
                decodedUtf8Bytes += when {
                    ch.code < 0x80 -> 1L
                    ch.code < 0x800 -> 2L
                    ch.isHighSurrogate() &&
                        i + 1 < read &&
                        chunk[i + 1].isLowSurrogate() -> {
                        i++
                        4L
                    }
                    ch.isHighSurrogate() &&
                        i + 1 >= read -> {
                        pendingHighSurrogate = true
                        0L
                    }
                    else -> 3L
                }
                i++
            }
            if (decodedUtf8Bytes > MAX_BACKUP_BYTES) {
                throw IllegalStateException(
                    "Backup file is too large (over ${MAX_BACKUP_BYTES / (1024 * 1024)} MB)."
                )
            }
            builder.append(chunk, 0, read)
        }
        if (pendingHighSurrogate) {
            decodedUtf8Bytes += 3L
            if (decodedUtf8Bytes > MAX_BACKUP_BYTES) {
                throw IllegalStateException(
                    "Backup file is too large (over ${MAX_BACKUP_BYTES / (1024 * 1024)} MB)."
                )
            }
        }
        // Round 31 Area A F8: editor re-saves as
        // UTF-16LE/BE (and now UTF-32LE/BE) decode with
        // their charset; the decoded BOM is U+FEFF and
        // stripLeadingBom removes it, as for UTF-8.
        // No BOM = UTF-8, exactly as before.
        return stripLeadingBom(builder.toString())
    }

    /**
     * Round 33 Area A F8: counts raw bytes against
     * [rawCap] and refuses a stream that keeps
     * returning 0 for a non-empty read buffer instead
     * of looping forever. Internal for tests.
     */
    internal class ZeroReadGuardInputStream(
        private val delegate: InputStream,
        private val rawCap: Long
    ) : InputStream() {
        private var total = 0L
        private var zeroReads = 0

        override fun read(): Int {
            val single = ByteArray(1)
            val read = read(single, 0, 1)
            return if (read < 0) {
                -1
            } else {
                single[0].toInt() and 0xFF
            }
        }

        override fun read(
            buffer: ByteArray,
            offset: Int,
            length: Int
        ): Int {
            if (length == 0) return 0
            while (true) {
                val read = delegate.read(
                    buffer, offset, length
                )
                if (read < 0) return -1
                if (read == 0) {
                    if (++zeroReads > MAX_ZERO_READS) {
                        throw IllegalStateException(
                            "Could not read the " +
                                "selected file."
                        )
                    }
                    continue
                }
                zeroReads = 0
                total += read
                if (total > rawCap) {
                    throw IllegalStateException(
                        "Backup file is too large (over ${MAX_BACKUP_BYTES / (1024 * 1024)} MB)."
                    )
                }
                return read
            }
        }
    }

    /** Round 56 Area A F5: ONE valid dateKey range
     *  for DAO / display / backup — 2000-01-01 ..
     *  today + [FUTURE_DATE_ALLOWANCE_DAYS], judged
     *  as a DATE against an explicit [today] (the
     *  caller's zone), never as epoch millis whose
     *  bound shifts with timezone. The DAO bound
     *  and every Kotlin re-judge derive from here. */
    internal fun maxValidDateKey(
        today: LocalDate = LocalDate.now()
    ): String = today
        .plusDays(FUTURE_DATE_ALLOWANCE_DAYS).toString()

    internal fun isValidDateKey(
        dateKey: String,
        today: LocalDate = LocalDate.now()
    ): Boolean {
        // F5: length judge before the regex — a mega
        // ledger key was regex-scanned whole.
        if (dateKey.length != 10) return false
        if (!dateRegex.matches(dateKey)) return false
        return try {
            // Future days are rejected too: a restored future row would
            // sit in History/streak maths as a day that has not happened.
            // Ancient days likewise (P3-9).
            val parsed = LocalDate.parse(dateKey)
            !parsed.isAfter(today.plusDays(FUTURE_DATE_ALLOWANCE_DAYS)) &&
                !parsed.isBefore(MIN_DATE)
        } catch (_: DateTimeParseException) {
            false
        }
    }

    /**
     * Round 46 Area A F2: encode outcome. A local row
     * whose IDENTITY is invalid (a dateKey decode /
     * Firestore refuse — future-dated past the +2d
     * allowance, ancient, or not a date; a counter id
     * outside the id shape) cannot be healed in place
     * (the identity is the primary key) and must not
     * fail the WHOLE backup forever, nor be dropped
     * silently. [encodeWithOutcome] leaves exactly
     * those rows out and counts them; the rows stay
     * on the phone (quarantined in place — a
     * future-dated day exports by itself once its
     * date arrives) and the caller warns the user.
     * Every other corrupt field still fails loudly.
     */
    data class EncodeOutcome(
        val json: String,
        val skippedInvalidDays: Int,
        val skippedInvalidCounters: Int,
        // Round 63 Area A F11: negative
        // group-ledger days skipped at
        // encode (see encodeWithOutcome).
        val skippedInvalidLedgerDays: Int = 0
    ) {
        val skippedInvalidTotal: Int
            get() = skippedInvalidDays +
                skippedInvalidCounters +
                skippedInvalidLedgerDays
    }

    /** Strict encode: an invalid-identity row fails
     *  loudly (never a silent drop) for callers with
     *  no warning channel. The export path uses
     *  [encodeWithOutcome] and warns instead. */
    fun encode(
        profile: UserProfileEntity?,
        days: List<DailyCountEntity>,
        customCounters: List<CustomCounterEntity> = emptyList(),
        groups: List<JSONObject> = emptyList(),
        groupDailyLedger: Map<String, Map<String, Long>> = emptyMap()
    ): String {
        val outcome = encodeWithOutcome(
            profile, days, customCounters, groups,
            groupDailyLedger
        )
        require(outcome.skippedInvalidTotal == 0) {
            "Cannot export backup: " +
                "${outcome.skippedInvalidTotal} record(s) " +
                "have an invalid date or id."
        }
        return outcome.json
    }

    fun encodeWithOutcome(
        profile: UserProfileEntity?,
        days: List<DailyCountEntity>,
        customCounters: List<CustomCounterEntity> = emptyList(),
        // Round 1 P1-3: groups previously never reached a backup — clear app
        // data meant groups gone forever. Callers pass the user's groups as
        // raw JSON (GroupRepository.encodeGroupForBackup).
        groups: List<JSONObject> = emptyList(),
        // Fix 322 Step 7: the group daily ledger (groupId -> dateKey ->
        // count). Without it a restore brought the groups back with an
        // empty history.
        groupDailyLedger: Map<String, Map<String, Long>> = emptyMap()
    ): EncodeOutcome {
        // Round 2 Area A P3-9: export must not silently drop a day /
        // counter the decoder would reject (>100M count, future or
        // ancient date) — the old path wrote it, then the round-trip
        // gate failed with a cryptic mismatch (or, without the gate,
        // the restore silently lost it). Fail loudly, naming the row,
        // BEFORE any file is opened/truncated by the caller.
        // Round 3 Area A P3: encode validates everything decode would
        // drop/truncate — profile fields, names, duplicates, entry
        // counts — failing loudly BEFORE a file is written instead of
        // producing a backup that restores less than it held.
        require(days.size <= MAX_BACKUP_DAYS) { "Cannot export backup: too many daily counts." }
        require(customCounters.count { !it.isDeleted } <= MAX_BACKUP_COUNTERS) {
            "Cannot export backup: too many custom counters."
        }
        require(groups.size <= MAX_BACKUP_GROUPS) { "Cannot export backup: too many groups." }
        require(groupDailyLedger.size <= MAX_BACKUP_LEDGER_GROUPS) {
            "Cannot export backup: too many group histories."
        }
        if (profile != null) {
            require(!boundedBackupNameSpan(profile.displayName).isNullOrEmpty()) {
                "Cannot export backup: display name is invalid."
            }
            require(profile.dailyTarget in 1..10_000_000) {
                "Cannot export backup: daily target is invalid."
            }
            require(profile.reminder1Hour in 0..23 && profile.reminder2Hour in 0..23 &&
                profile.reminder1Minute in 0..59 && profile.reminder2Minute in 0..59) {
                "Cannot export backup: reminder time is invalid."
            }
            require(profile.startedAtMillis == 0L ||
                isAllowedMillis(profile.startedAtMillis)) {
                "Cannot export backup: start date is invalid."
            }
            require(listOf(
                profile.displayNameUpdatedAtMillis,
                profile.dailyTargetUpdatedAtMillis,
                profile.remindersUpdatedAtMillis,
                profile.themeUpdatedAtMillis
            ).all { it == 0L || isAllowedMillis(it) }) {
                "Cannot export backup: profile edit time is invalid."
            }
        }
        // Round 46 Area A F2: partition out the
        // invalid-identity rows (counted for the
        // caller's warning, kept on the phone);
        // everything else validates exactly as before.
        val validDays = days.filter { isValidDateKey(it.dateKey) }
        val skippedInvalidDays = days.size - validDays.size
        val activeCounters =
            customCounters.filter { !it.isDeleted }
        val validCounters =
            activeCounters.filter { isValidId(it.id) }
        val skippedInvalidCounters =
            activeCounters.size - validCounters.size
        val seenDayKeys = mutableSetOf<String>()
        for (day in validDays) {
            require(seenDayKeys.add(day.dateKey)) {
                "Cannot export backup: duplicate day ${capErrorDetailText(day.dateKey, 40)}."
            }
            require(day.count in 0L..MAX_COUNT) {
                "Cannot export backup: count for ${capErrorDetailText(day.dateKey, 40)} is over the supported maximum."
            }
            require(day.dailyTarget == 0 || day.dailyTarget in 1..10_000_000) {
                "Cannot export backup: target for ${capErrorDetailText(day.dateKey, 40)} is invalid."
            }
            require(day.updatedAtMillis == 0L ||
                isAllowedMillis(day.updatedAtMillis)) {
                "Cannot export backup: edit time for ${capErrorDetailText(day.dateKey, 40)} is invalid."
            }
            require(day.lastSyncedCount == -1L || day.lastSyncedCount in 0L..MAX_COUNT) {
                "Cannot export backup: sync state for ${capErrorDetailText(day.dateKey, 40)} is invalid."
            }
        }
        val seenCounterIds = mutableSetOf<String>()
        for (counter in validCounters) {
            require(seenCounterIds.add(counter.id)) {
                "Cannot export backup: duplicate counter ${capErrorDetailText(counter.name, 80)}."
            }
            require(!boundedBackupNameSpan(counter.name).isNullOrEmpty()) {
                "Cannot export backup: a counter name is invalid."
            }
            require(counter.targetCount in 1L..MAX_COUNT && counter.currentCount in 0L..MAX_COUNT) {
                "Cannot export backup: counter ${capErrorDetailText(counter.name, 80)} is over the supported maximum."
            }
            require(counter.lastSyncedCount == -1L || counter.lastSyncedCount in 0L..MAX_COUNT) {
                "Cannot export backup: sync state for counter ${capErrorDetailText(counter.name, 80)} is invalid."
            }
            require(counter.updatedAtMillis == 0L ||
                isAllowedMillis(counter.updatedAtMillis)) {
                "Cannot export backup: edit time for counter ${capErrorDetailText(counter.name, 80)} is invalid."
            }
        }
        val seenGroupIdsEncode = mutableSetOf<String>()
        for (group in groups) {
            // Round 38 Area B F1: string-only id (optString
            // coerced a numeric id into a valid-looking one).
            val gid = (group.opt("id") as? String)
                ?.let { boundedTrimmedSpan(it, MAX_ID_LENGTH) }
                .orEmpty()
            require(isValidId(gid)) { "Cannot export backup: a group has an invalid id." }
            require(seenGroupIdsEncode.add(gid)) { "Cannot export backup: duplicate group." }
            // Round 56 Area A F1: group names route
            // through the ONE name predicate at the
            // backup boundary too — an invisible-only
            // group name refuses encode loudly (like
            // a counter name) instead of writing a
            // group restore would silently drop.
            // Embedded invisibles strip at the
            // group decode (canonicalGroupName).
            val groupNameSpeakable =
                (group.opt("name") as? String)?.let {
                    firstSpeakableNameIndex(
                        it, MAX_NAME_STRIP_WINDOW_CHARS
                    ) >= 0
                } == true
            require(groupNameSpeakable) {
                "Cannot export backup: a group name is invalid."
            }
        }
        // Round 63 Area A F11: a NEGATIVE
        // ledger day was skipped silently at
        // encode (count <= 0 continue) — the
        // export reported plain success
        // while a corrupt group-history row
        // vanished, unlike every other
        // invalid-identity skip, which is
        // counted and warned. Negative days
        // now count into the skipped total
        // (strict encode refuses, the export
        // path warns); a ZERO day is no
        // count at all and still skips
        // uncounted, matching decode below.
        var skippedInvalidLedgerDays = 0
        for ((gid, daysMap) in groupDailyLedger) {
            require(isValidId(gid)) { "Cannot export backup: a group history has an invalid id." }
            require(daysMap.size <= MAX_BACKUP_LEDGER_DAYS_PER_GROUP) {
                "Cannot export backup: a group history is too large."
            }
            for ((dateKey, count) in daysMap) {
                if (count < 0L) {
                    skippedInvalidLedgerDays++
                    continue
                }
                if (count == 0L) continue
                require(isValidDateKey(dateKey) && count <= MAX_COUNT) {
                    "Cannot export backup: group history for ${capErrorDetailText(dateKey, 40)} is invalid or over the supported maximum."
                }
            }
        }
        val root = JSONObject().apply {
            put("app", BACKUP_APP_NAME)
            put("version", BACKUP_FORMAT_VERSION)
            put("exportedAtMillis", System.currentTimeMillis())
            if (profile != null) {
                put("profile", JSONObject().apply {
                    put("displayName", boundedBackupNameSpan(profile.displayName).orEmpty())
                    put("dailyTarget", profile.dailyTarget)
                    put("reminder1Hour", profile.reminder1Hour)
                    put("reminder1Minute", profile.reminder1Minute)
                    put("reminder2Hour", profile.reminder2Hour)
                    put("reminder2Minute", profile.reminder2Minute)
                    put("remindersEnabled", profile.remindersEnabled)
                    put("startedAtMillis", profile.startedAtMillis)
                    put("themeMode", com.example.ui.theme.AppThemeMode.fromStorageKey(profile.themeMode).storageKey)
                    if (profile.displayNameUpdatedAtMillis > 0L) {
                        put("displayNameUpdatedAtMillis", profile.displayNameUpdatedAtMillis)
                    }
                    if (profile.dailyTargetUpdatedAtMillis > 0L) {
                        put("dailyTargetUpdatedAtMillis", profile.dailyTargetUpdatedAtMillis)
                    }
                    if (profile.remindersUpdatedAtMillis > 0L) {
                        put("remindersUpdatedAtMillis", profile.remindersUpdatedAtMillis)
                    }
                    if (profile.themeUpdatedAtMillis > 0L) {
                        put("themeUpdatedAtMillis", profile.themeUpdatedAtMillis)
                    }
                })
            }
            val arr = JSONArray()
            validDays.sortedBy { it.dateKey }.forEach { day ->
                arr.put(JSONObject().apply {
                    put("dateKey", day.dateKey)
                    put("count", day.count)
                    if (day.updatedAtMillis > 0L) {
                        put("updatedAtMillis", day.updatedAtMillis)
                    }
                    // R4-C9: carry the day's own target so a restore keeps it.
                    if (day.dailyTarget > 0) {
                        put("dailyTarget", day.dailyTarget)
                    }
                    // Round 3 Area A P1-2: carry the sync baseline.
                    if (day.lastSyncedCount >= 0L) {
                        put("lastSyncedCount", day.lastSyncedCount)
                    }
                })
            }
            put("dailyCounts", arr)

            val countersArr = JSONArray()
            validCounters.forEach { c ->
                countersArr.put(JSONObject().apply {
                    put("id", c.id)
                    put("name", boundedBackupNameSpan(c.name).orEmpty())
                    put("targetCount", c.targetCount)
                    put("currentCount", c.currentCount)
                    // Round 3 Area A P1-2: baseline + edit time.
                    if (c.lastSyncedCount >= 0L) put("lastSyncedCount", c.lastSyncedCount)
                    if (c.updatedAtMillis > 0L) put("updatedAtMillis", c.updatedAtMillis)
                })
            }
            put("customCounters", countersArr)

            // Round 1 P1-3: groups are local-only (no cloud sync), so the
            // backup is their only durability. Stored verbatim as the same
            // JSON the groups registry uses.
            if (groups.isNotEmpty()) {
                val groupsArr = JSONArray()
                groups.forEach { groupsArr.put(it) }
                put("groups", groupsArr)
            }

            // Fix 322 Step 7: the group daily ledger rides with the
            // backup — group history is local-only too, and a restore
            // without it brought the groups back with an empty history.
            if (groupDailyLedger.isNotEmpty()) {
                val ledgerObj = JSONObject()
                for ((groupId, daysMap) in groupDailyLedger) {
                    if (daysMap.isEmpty()) continue
                    val daysObj = JSONObject()
                    for ((dateKey, count) in daysMap) {
                        if (count > 0L) daysObj.put(dateKey, count)
                    }
                    if (daysObj.length() > 0) ledgerObj.put(groupId, daysObj)
                }
                if (ledgerObj.length() > 0) put("groupDailyLedger", ledgerObj)
            }
        }
        // Round 15 Area A P3-2: export must refuse what
        // restore would refuse. Entry caps alone let a
        // backup pass 16 MB (verbatim group JSON, a full
        // ledger) — export reported success and the file
        // could never be restored (readBackupTextBounded
        // cap). Compact encoding (pretty-print inflated
        // size ~2x for no reader benefit) and a hard size
        // check with a clear failure BEFORE any file is
        // opened by the caller.
        val encoded = root.toString()
        require(
            encoded.toByteArray(Charsets.UTF_8).size <=
                MAX_BACKUP_BYTES
        ) {
            "Cannot export backup: the backup is larger " +
                "than ${MAX_BACKUP_BYTES / (1024 * 1024)} MB " +
                "and could not be restored. Delete old " +
                "groups or counters and export again."
        }
        return EncodeOutcome(
            json = encoded,
            skippedInvalidDays = skippedInvalidDays,
            skippedInvalidCounters = skippedInvalidCounters,
            skippedInvalidLedgerDays =
                skippedInvalidLedgerDays
        )
    }

    /**
     * Round 9 Area A P3: exact bounded integer read. JSONObject
     * optInt truncates through Number.intValue(), so a crafted
     * 4294967297 (2^32 + 1) wrapped to 1 and passed the range
     * check. Only an exact integral value inside [range] counts;
     * fractional, non-finite and out-of-range values are dropped.
     */
    internal fun boundedInt(obj: JSONObject, key: String, range: IntRange): Int? =
        boundedLong(obj, key, range.first.toLong()..range.last.toLong())?.toInt()

    /**
     * Round 10 Area A P3-8: exact bounded long read, the Long twin
     * of [boundedInt]. JSONObject optLong truncates through
     * Number.longValue(), so a crafted fractional count (1.9)
     * silently restored as 1 and a fractional timestamp/baseline
     * was accepted as its floor. Only an exact integral value
     * inside [range] counts; fractional, non-finite and
     * out-of-range values return null and the caller drops (and
     * counts) the entry. Ranges used here stay far below 2^53,
     * so the Double integrality check is exact.
     */
    internal fun boundedLong(obj: JSONObject, key: String, range: LongRange): Long? {
        val raw = obj.opt(key) ?: return null
        val value: Long = when (raw) {
            is Number -> {
                val asDouble = raw.toDouble()
                if (!asDouble.isFinite() || asDouble % 1.0 != 0.0) return null
                // Reject before toLong() can saturate/wrap.
                if (asDouble < range.first.toDouble() ||
                    asDouble > range.last.toDouble()
                ) return null
                raw.toLong()
            }
            // F5: span-judge before parsing — mega
            // digits / mega padding never reach
            // trim()/toLongOrNull whole.
            // Round 59 Area A F2: Nd digits and
            // the thousands separators (ASCII
            // comma / U+066C) read like the
            // global-total judge — an Nd or
            // grouped backup count was dropped
            // whole. Fractional (either decimal
            // separator) still rejects.
            is String -> boundedTrimmedSpan(
                raw, MAX_NUMERIC_SPAN_CHARS
            )?.let {
                // Round 60 Area A F5: grouped
                // judge — malformed grouping
                // rejects, legit 1'000 / 1 000 /
                // NBSP / 1_000 / fullwidth comma
                // read like 1,000.
                parseGroupedLongOrNull(
                    normalizeNdDigits(it)
                )
            } ?: return null
            else -> return null
        }
        return value.takeIf { it in range }
    }

    // P3-8: a present-but-fractional optional long field rejects
    // its entry instead of being silently floored. (An integral
    // out-of-range stamp keeps the old normalize-to-0 handling —
    // only the truncation is new poison.)
    private fun hasFractionalLongField(
        obj: JSONObject,
        key: String
    ): Boolean {
        val raw = obj.opt(key) ?: return false
        return when (raw) {
            is Number -> {
                val asDouble = raw.toDouble()
                !asDouble.isFinite() || asDouble % 1.0 != 0.0
            }
            is String -> {
                // F5: one bounded span, parsed once —
                // an over-span numeric string is poison
                // (rejects its entry), never parsed whole.
                val span = boundedTrimmedSpan(
                    raw, MAX_NUMERIC_SPAN_CHARS
                ) ?: return true
                // Round 59 Area A F2: judge the
                // Nd/separator-normalised form, so
                // an Nd fractional rejects its
                // entry like the ASCII twin.
                // Round 60 Area A F5: grouping
                // separators drop only in the
                // well-formed positions (between
                // digits); a malformed grouping
                // keeps its separators so the
                // double judge below refuses it
                // instead of inventing a value.
                val ndNormalized = normalizeNdDigits(span)
                val normalized =
                    stripGroupingSeparatorsOrNull(
                        ndNormalized
                    ) ?: ndNormalized.replace(
                        Regex(
                            "(?<=[0-9])[, '\u2019" +
                                "\u00A0\u202F_\uFF0C\t\u2009]" +
                                "(?=[0-9])"
                        ),
                        ""
                    )
                normalized.toLongOrNull() == null &&
                    normalized.toDoubleOrNull()
                        ?.let {
                            !it.isFinite() || it % 1.0 != 0.0
                        } == true
            }
            else -> false
        }
    }

    fun decode(jsonText: String): BackupPayload {
        val root = JSONObject(stripLeadingBom(jsonText))
        // Round 29 Area A F3 (fail closed, see
        // BACKUP_FORMAT_VERSION): refuse a backup this
        // build cannot fully understand instead of
        // restoring the parts it recognises. The version
        // must be an exact integer when present — a
        // fractional or non-numeric version is not a
        // format any build wrote. Missing version/app stays the
        // legacy path (structure judged below and by
        // verifyBackupRoundTrip).
        if (root.has("app") && !root.isNull("app")) {
            val appTag = root.opt("app") as? String
            require(
                appTag?.let {
                    boundedTrimmedSpan(it, MAX_NUMERIC_SPAN_CHARS)
                } == BACKUP_APP_NAME
            ) {
                FOREIGN_BACKUP_MESSAGE
            }
        }
        if (root.has("version") && !root.isNull("version")) {
            val version = boundedLong(root, "version", 1L..Long.MAX_VALUE / 4)
                ?: throw IllegalArgumentException(
                    "Unrecognized backup format."
                )
            require(version <= BACKUP_FORMAT_VERSION) {
                NEWER_BACKUP_MESSAGE
            }
        }
        val exportedAtMillis = boundedLong(
            root, "exportedAtMillis", MIN_MILLIS..maxAllowedMillis()
        ) ?: 0L
        val profileObj = root.optJSONObject("profile")
        // Round 15 Area A P3-3: a present-but-non-array
        // section is dropped work, counted — optJSONArray
        // silently turned {"dailyCounts": {...}} into an
        // empty restore reported as plain success (the
        // profile/ledger twins were counted in Round 14).
        fun sectionDropped(key: String): Int =
            if (root.has(key) && !root.isNull(key) &&
                root.optJSONArray(key) == null
            ) 1 else 0
        val arr = root.optJSONArray("dailyCounts") ?: JSONArray()
        val dayUpdatedAtMillisMap = mutableMapOf<String, Long>()
        val dayDailyTargetsMap = mutableMapOf<String, Int>()
        val dayLastSyncedCountsMap = mutableMapOf<String, Long>()
        // Round 1 Area A: duplicate dateKeys collapse to the highest
        // count (restore merges by max anyway; duplicates previously
        // double-counted restoredItems and let the last copy win the
        // expected-count verification).
        val dayCountsByKey = linkedMapOf<String, Long>()
        // Round 7 Area A P3 (codec duplicates): duplicate days
        // merged field-by-field (max count, max stamp, max
        // baseline, last target) into a Frankenstein row no
        // export ever held. The whole entry now wins by
        // (updatedAt, count) and every field comes from it.
        val dayWinnerStampByKey = mutableMapOf<String, Long>()
        // Round 2 Area A P3-9: only INVALID entries count as dropped;
        // a valid duplicate collapsing into one row is not a skip.
        var invalidDays = sectionDropped("dailyCounts")
        // Round 3 Area A P3: entries past the cap are dropped+counted,
        // never iterated into Room.
        if (arr.length() > MAX_BACKUP_DAYS) invalidDays += arr.length() - MAX_BACKUP_DAYS
        for (i in 0 until minOf(arr.length(), MAX_BACKUP_DAYS)) {
            val item = arr.optJSONObject(i)
            if (item == null) { invalidDays++; continue }
            val dateKey = (item.opt("dateKey") as? String)
                ?.let { boundedTrimmedSpan(it, 10) }
                .orEmpty()
            val count = boundedLong(item, "count", 0L..MAX_COUNT)
            if (isValidDateKey(dateKey) && count != null &&
                !hasFractionalLongField(item, "updatedAtMillis") &&
                !hasFractionalLongField(item, "lastSyncedCount")
            ) {
                val updatedAt = boundedLong(
                    item, "updatedAtMillis", 0L..maxAllowedMillis()
                )?.takeIf { isAllowedMillis(it) } ?: 0L
                val previousCount = dayCountsByKey[dateKey]
                val previousStamp = dayWinnerStampByKey[dateKey] ?: -1L
                val wins = previousCount == null ||
                    updatedAt > previousStamp ||
                    (updatedAt == previousStamp && count > previousCount)
                if (wins) {
                    dayCountsByKey[dateKey] = count
                    dayWinnerStampByKey[dateKey] = updatedAt
                    if (updatedAt > 0L) {
                        dayUpdatedAtMillisMap[dateKey] = updatedAt
                    } else {
                        dayUpdatedAtMillisMap.remove(dateKey)
                    }
                    val baseline = boundedLong(
                        item, "lastSyncedCount", 0L..MAX_COUNT
                    )
                    if (baseline != null) {
                        dayLastSyncedCountsMap[dateKey] = baseline
                    } else {
                        dayLastSyncedCountsMap.remove(dateKey)
                    }
                    // R4-C9: a day's own target, when recorded.
                    // Round 9 Area A P3: optInt truncates a
                    // crafted >2^31 value (4294967297 -> 1) into
                    // range — read it bounded instead.
                    val dayTarget = boundedInt(item, "dailyTarget", 1..10_000_000)
                    if (dayTarget != null) {
                        dayDailyTargetsMap[dateKey] = dayTarget
                    } else {
                        dayDailyTargetsMap.remove(dateKey)
                    }
                }
            } else {
                invalidDays++
            }
        }
        val days = dayCountsByKey.entries.map { it.key to it.value }
        val countersArr = root.optJSONArray("customCounters") ?: JSONArray()
        // Round 1 Area A: duplicate counter ids collapse to the highest
        // current count, and target/current are bounded to the app's
        // 100M cap (see MAX_COUNT).
        val countersById = linkedMapOf<String, BackupCustomCounter>()
        var invalidCounters = sectionDropped("customCounters")
        if (countersArr.length() > MAX_BACKUP_COUNTERS) {
            invalidCounters += countersArr.length() - MAX_BACKUP_COUNTERS
        }
        for (i in 0 until minOf(countersArr.length(), MAX_BACKUP_COUNTERS)) {
            val item = countersArr.optJSONObject(i)
            if (item == null) { invalidCounters++; continue }
            // Round 38 Area B F1: string-only id/name —
            // a numeric id/name coerced through optString
            // restored a counter the backup never held.
            val id = (item.opt("id") as? String)
                ?.let { boundedTrimmedSpan(it, MAX_ID_LENGTH) }
                .orEmpty()
            // Round 55 Area A F2: invisible-only
            // counter name drops+counts like blank.
            val name = (item.opt("name") as? String)
                ?.let { boundedBackupNameSpan(it) }
                .orEmpty()
            val target = boundedLong(item, "targetCount", 1L..MAX_COUNT)
            val current = boundedLong(item, "currentCount", 0L..MAX_COUNT)
            // Round 13 Area A P3-9: an over-long counter name
            // was silently truncated to 80 — the entry is
            // invalid (encode refuses it too), so it is
            // dropped and counted as skipped.
            if (isValidId(id) &&
                name.length in 1..MAX_DISPLAY_NAME_LENGTH &&
                target != null && current != null &&
                !hasFractionalLongField(item, "lastSyncedCount") &&
                !hasFractionalLongField(item, "updatedAtMillis")
            ) {
                val counterBaseline = boundedLong(
                    item, "lastSyncedCount", 0L..MAX_COUNT
                ) ?: -1L
                val counterUpdatedAt = boundedLong(
                    item, "updatedAtMillis", 0L..maxAllowedMillis()
                )?.takeIf { isAllowedMillis(it) } ?: 0L
                val candidate = BackupCustomCounter(
                    id, name, target, current, counterBaseline, counterUpdatedAt
                )
                // Whole-entry winner by (updatedAt, count) —
                // an equal-count newer rename/target used to
                // lose to the first copy.
                val previous = countersById[id]
                if (previous == null ||
                    candidate.updatedAtMillis > previous.updatedAtMillis ||
                    (candidate.updatedAtMillis == previous.updatedAtMillis &&
                        current > previous.currentCount)
                ) {
                    countersById[id] = candidate
                }
            } else {
                invalidCounters++
            }
        }
        val counters = countersById.values.toList()
        // Round 1 P1-3: groups arrive as raw JSON; only shape-checked here
        // (object with a plausible id). GroupRepository decodes them into
        // GroupItems at restore time and drops anything it cannot parse.
        val groupsArr = root.optJSONArray("groups") ?: JSONArray()
        var invalidGroups = sectionDropped("groups")
        val seenGroupIds = mutableSetOf<String>()
        if (groupsArr.length() > MAX_BACKUP_GROUPS) {
            invalidGroups += groupsArr.length() - MAX_BACKUP_GROUPS
        }
        val groupsById = linkedMapOf<String, JSONObject>()
        for (i in 0 until minOf(groupsArr.length(), MAX_BACKUP_GROUPS)) {
            val item = groupsArr.optJSONObject(i)
            val gid = (item?.opt("id") as? String)
                ?.let { boundedTrimmedSpan(it, MAX_ID_LENGTH) }
                .orEmpty()
            // Round 56 Area A F1: an invisible-only
            // group name drops+counts here — the old
            // shape-only check let it win the
            // duplicate-newest race, then the group
            // decode dropped it uncounted and the
            // older valid copy was already gone.
            val groupNameOk = item != null &&
                (item.opt("name") as? String)?.let {
                    firstSpeakableNameIndex(
                        it, MAX_NAME_STRIP_WINDOW_CHARS
                    ) >= 0
                } == true
            if (item != null && isValidId(gid) && groupNameOk &&
                !hasFractionalLongField(item, "updatedAtMillis")
            ) {
                // Duplicate group ids collapse to the newest
                // copy (not a skip, P3-9) — first-wins kept a
                // stale registry entry over a newer one.
                // Round 8 Area A P2 (group duplicate stamp):
                // the stamp was compared RAW, unlike every
                // other backup stamp — a duplicate carrying a
                // far-future updatedAtMillis always won, and
                // the raw value then rode into the registry
                // restore, where it beat every later local
                // edit forever. Bound it like the rest and
                // normalize the surviving copy, so downstream
                // never sees the poisoned stamp.
                seenGroupIds.add(gid)
                val boundedStamp = boundedLong(
                    item, "updatedAtMillis", 0L..maxAllowedMillis()
                )?.takeIf { isAllowedMillis(it) } ?: 0L
                item.put("updatedAtMillis", boundedStamp)
                val previous = groupsById[gid]
                if (previous == null ||
                    boundedStamp >= (boundedLong(
                        previous, "updatedAtMillis", 0L..maxAllowedMillis()
                    ) ?: 0L)
                ) {
                    groupsById[gid] = item
                }
            } else {
                invalidGroups++
            }
        }
        val groups = groupsById.values.toList()
        // Fix 322 Step 7: the group daily ledger — groupId -> dateKey ->
        // count. Invalid group ids, dates or counts are dropped (and
        // counted) rather than failing the whole restore.
        val ledgerObj = root.optJSONObject("groupDailyLedger")
        var droppedLedgerDays = 0
        // Round 14 Area A P3-3: a present-but-non-object
        // ledger is dropped work, counted — not silence.
        if (root.has("groupDailyLedger") &&
            !root.isNull("groupDailyLedger") && ledgerObj == null
        ) {
            droppedLedgerDays++
        }
        val groupDailyLedger = buildMap {
            if (ledgerObj != null) {
                val groupIds = ledgerObj.keys()
                var ledgerGroupsSeen = 0
                while (groupIds.hasNext()) {
                    val gid = groupIds.next()
                    ledgerGroupsSeen++
                    if (ledgerGroupsSeen > MAX_BACKUP_LEDGER_GROUPS) {
                        // P3-3: count the excess group's DAYS,
                        // not 1 per group — a 500-day excess
                        // group reported as 1 skipped entry.
                        droppedLedgerDays += ledgerObj
                            .optJSONObject(gid)?.length()
                            ?.coerceAtLeast(1) ?: 1
                        continue
                    }
                    val daysObj = ledgerObj.optJSONObject(gid)
                    if (!isValidId(gid) || daysObj == null) {
                        droppedLedgerDays += daysObj?.length()
                            ?.coerceAtLeast(1) ?: 1
                        continue
                    }
                    val daysMap = buildMap {
                        val dateKeys = daysObj.keys()
                        var ledgerDaysSeen = 0
                        while (dateKeys.hasNext()) {
                            val dateKey = dateKeys.next()
                            ledgerDaysSeen++
                            if (ledgerDaysSeen > MAX_BACKUP_LEDGER_DAYS_PER_GROUP) {
                                droppedLedgerDays++
                                continue
                            }
                            // Round 63 Area A F11: a
                            // zero ledger day is no
                            // count — skipped
                            // uncounted, like encode
                            // writes it (absent). It
                            // counted as dropped
                            // work, so a clean
                            // restore warned about a
                            // loss that never
                            // existed. A negative
                            // day still drops+counts.
                            val rawCount = boundedLong(
                                daysObj, dateKey,
                                Long.MIN_VALUE / 4..MAX_COUNT
                            )
                            if (rawCount == 0L &&
                                isValidDateKey(dateKey)
                            ) {
                                continue
                            }
                            val count = rawCount
                                ?.takeIf { it >= 1L }
                            if (isValidDateKey(dateKey) && count != null) {
                                put(dateKey, count)
                            } else {
                                droppedLedgerDays++
                            }
                        }
                    }
                    if (daysMap.isNotEmpty()) put(gid, daysMap)
                }
            }
        }
        // Round 14 Area A P3-3: profile fields are strict-
        // typed and every present-but-invalid one is
        // COUNTED in droppedProfileFields. Before, only an
        // over-long name counted: a string dailyTarget /
        // reminder time / startedAtMillis silently became
        // null, remindersEnabled "yes"/1 coerced through
        // optBoolean, and a numeric themeMode coerced
        // through optString into a theme the backup never
        // held — restore reported plain success while
        // profile fields were dropped or invented. Encode
        // writes exact JSON types, so anything else did
        // not come from the app. Absent fields (old
        // backups) stay null and uncounted; startedAtMillis
        // 0 is encode's "unknown" and also uncounted.
        var droppedProfileFields = 0
        if (root.has("profile") && !root.isNull("profile") &&
            profileObj == null
        ) {
            droppedProfileFields++
        }
        fun strictProfileLong(key: String, range: LongRange): Long? {
            val obj = profileObj ?: return null
            if (!obj.has(key) || obj.isNull(key)) return null
            val raw = obj.opt(key)
            val value = (raw as? Number)?.let { number ->
                val asDouble = number.toDouble()
                if (!asDouble.isFinite() ||
                    asDouble % 1.0 != 0.0 ||
                    asDouble < range.first.toDouble() ||
                    asDouble > range.last.toDouble()
                ) {
                    null
                } else {
                    number.toLong()
                }
            }
            if (value == null) droppedProfileFields++
            return value
        }
        fun strictProfileInt(key: String, range: IntRange): Int? =
            strictProfileLong(
                key, range.first.toLong()..range.last.toLong()
            )?.toInt()
        // Round 55 Area A F3: a profile stamp of 0 is
        // the absent/unknown sentinel (encode omits
        // it, older/hand-carried backups may carry it
        // explicitly, exactly like startedAtMillis 0)
        // — it read as present-but-invalid against
        // MIN_MILLIS and counted a dropped field, so
        // a clean restore warned about dropped work
        // that never existed. Zero reads absent with
        // no count, for every stamp field; a real
        // invalid stamp still drops+counts.
        fun strictProfileStamp(key: String): Long {
            val obj = profileObj ?: return 0L
            if (!obj.has(key) || obj.isNull(key)) return 0L
            val raw = obj.opt(key)
            if (raw is Number && raw.toDouble() == 0.0) {
                return 0L
            }
            return strictProfileLong(
                key, MIN_MILLIS..maxAllowedMillis()
            ) ?: 0L
        }
        val profileDisplayName: String? = run {
            val obj = profileObj ?: return@run null
            if (!obj.has("displayName") ||
                obj.isNull("displayName")
            ) {
                return@run null
            }
            val raw = obj.opt("displayName") as? String
            // F5: span-judge — mega padding around a
            // valid name still restores; a mega name
            // is dropped+counted without a trim copy.
            // Round 55 Area A F2: an invisible-only
            // name drops+counts like a blank one.
            val trimmed = raw?.let {
                boundedBackupNameSpan(it)
            }
            // P3-9: an over-long name is dropped and
            // counted, never silently truncated.
            if (trimmed.isNullOrBlank() ||
                trimmed.length > MAX_DISPLAY_NAME_LENGTH
            ) {
                droppedProfileFields++
                null
            } else {
                trimmed
            }
        }
        val profileDailyTarget =
            strictProfileInt("dailyTarget", 1..10_000_000)
        val profileReminder1Hour =
            strictProfileInt("reminder1Hour", 0..23)
        val profileReminder1Minute =
            strictProfileInt("reminder1Minute", 0..59)
        val profileReminder2Hour =
            strictProfileInt("reminder2Hour", 0..23)
        val profileReminder2Minute =
            strictProfileInt("reminder2Minute", 0..59)
        val profileRemindersEnabled: Boolean? = run {
            val obj = profileObj ?: return@run null
            if (!obj.has("remindersEnabled") ||
                obj.isNull("remindersEnabled")
            ) {
                return@run null
            }
            val raw = obj.opt("remindersEnabled") as? Boolean
            if (raw == null) droppedProfileFields++
            raw
        }
        val profileStartedAtMillis: Long? = run {
            val obj = profileObj ?: return@run null
            if (!obj.has("startedAtMillis") ||
                obj.isNull("startedAtMillis")
            ) {
                return@run null
            }
            // 0 = unknown (encode writes it); not a drop.
            val raw = obj.opt("startedAtMillis")
            if (raw is Number && raw.toDouble() == 0.0) {
                return@run null
            }
            strictProfileLong(
                "startedAtMillis", MIN_MILLIS..maxAllowedMillis()
            )
        }
        val profileThemeMode: String? = run {
            val obj = profileObj ?: return@run null
            if (!obj.has("themeMode") || obj.isNull("themeMode")) {
                return@run null
            }
            // F5: bounded span instead of an
            // isNotBlank scan over a mega string.
            val raw = (obj.opt("themeMode") as? String)
                ?.let { boundedTrimmedSpan(it, MAX_NUMERIC_SPAN_CHARS) }
                ?.takeIf { it.isNotEmpty() }
            if (raw == null) {
                droppedProfileFields++
                null
            } else {
                // A legacy string key (e.g. "red") still
                // normalizes to B&W, as before.
                com.example.ui.theme.AppThemeMode
                    .fromStorageKey(raw).storageKey
            }
        }
        val profileNameStamp = strictProfileStamp("displayNameUpdatedAtMillis")
        val profileTargetStamp = strictProfileStamp("dailyTargetUpdatedAtMillis")
        val profileRemindersStamp = strictProfileStamp("remindersUpdatedAtMillis")
        val profileThemeStamp = strictProfileStamp("themeUpdatedAtMillis")
        return BackupPayload(
            displayName = profileDisplayName,
            droppedProfileFields = droppedProfileFields,
            dailyTarget = profileDailyTarget,
            reminder1Hour = profileReminder1Hour,
            reminder1Minute = profileReminder1Minute,
            reminder2Hour = profileReminder2Hour,
            reminder2Minute = profileReminder2Minute,
            remindersEnabled = profileRemindersEnabled,
            startedAtMillis = profileStartedAtMillis,
            days = days,
            customCounters = counters,
        droppedDays = invalidDays,
        droppedCounters = invalidCounters,
        groups = groups,
        droppedGroups = invalidGroups,
            themeMode = profileThemeMode,
            dayUpdatedAtMillis = dayUpdatedAtMillisMap,
            dayDailyTargets = dayDailyTargetsMap,
            groupDailyLedger = groupDailyLedger,
            droppedLedgerDays = droppedLedgerDays,
            exportedAtMillis = exportedAtMillis,
            dayLastSyncedCounts = dayLastSyncedCountsMap,
            displayNameUpdatedAtMillis = profileNameStamp,
            dailyTargetUpdatedAtMillis = profileTargetStamp,
            remindersUpdatedAtMillis = profileRemindersStamp,
            themeUpdatedAtMillis = profileThemeStamp
        )
    }

    /**
     * Restore-test gate: verifies that a backup JSON string is valid, contains recognizable
     * 1 Crore backup structure, and survives a full decode -> re-encode -> re-decode round-trip
     * without losing any daily count, custom counter, or startedAtMillis metadata.
     */
    fun verifyBackupRoundTrip(jsonText: String): Result<BackupPayload> {
        return try {
            val root = JSONObject(stripLeadingBom(jsonText))
            // Round 63 Area A F11: a present-
            // but-NULL dailyCounts is corrupt,
            // not an empty backup — has()
            // counted it as recognised
            // structure, decode read it as
            // absent, and the gate passed an
            // empty restore as success.
            // Encode always writes the array;
            // a null section fails the gate,
            // and recognised structure means a
            // NON-NULL section (or the app
            // tag) from here on.
            // Round 64 Area A F8: the same
            // present-but-NULL corruption
            // in any other section the
            // encoder writes (profile /
            // customCounters / groups /
            // groupDailyLedger / app /
            // version) fails the gate too
            // — decode read each as absent
            // and a valid dailyCounts
            // beside it passed an empty /
            // partial restore as success.
            // Encode never writes a null
            // section (absent instead).
            if (listOf(
                    "dailyCounts", "profile",
                    "customCounters", "groups",
                    "groupDailyLedger", "app",
                    "version"
                ).any { key ->
                    root.has(key) && root.isNull(key)
                }
            ) {
                return Result.failure(
                    IllegalArgumentException(
                        "Unrecognized backup format."
                    )
                )
            }
            fun hasSection(key: String): Boolean =
                root.has(key) && !root.isNull(key)
            val hasRecognizedStructure =
                hasSection("dailyCounts") ||
                hasSection("profile") ||
                hasSection("customCounters") ||
                hasSection("groups") ||
                root.optString("app") == BACKUP_APP_NAME
            if (!hasRecognizedStructure) {
                return Result.failure(IllegalArgumentException("Unrecognized backup format."))
            }

            val firstPass = decode(jsonText)
            val syntheticProfile = UserProfileEntity(
                userId = "verify_gate",
                displayName = firstPass.displayName ?: "Friend",
                dailyTarget = firstPass.dailyTarget ?: DuroodRepository.DEFAULT_DAILY_TARGET,
                setupCompleted = true,
                reminder1Hour = firstPass.reminder1Hour ?: 18,
                reminder1Minute = firstPass.reminder1Minute ?: 0,
                reminder2Hour = firstPass.reminder2Hour ?: 21,
                reminder2Minute = firstPass.reminder2Minute ?: 0,
                remindersEnabled = firstPass.remindersEnabled ?: true,
                startedAtMillis = firstPass.startedAtMillis ?: 0L,
                // Round 7 Area A P3: theme rides the synthetic
                // profile — it defaulted to bw, so a red-theme
                // backup passed the gate while the gate's own
                // re-encode silently dropped the theme.
                themeMode = firstPass.themeMode
                    ?: com.example.ui.theme.AppThemeMode.BLACK_AND_WHITE.storageKey,
                displayNameUpdatedAtMillis = firstPass.displayNameUpdatedAtMillis,
                dailyTargetUpdatedAtMillis = firstPass.dailyTargetUpdatedAtMillis,
                remindersUpdatedAtMillis = firstPass.remindersUpdatedAtMillis,
                themeUpdatedAtMillis = firstPass.themeUpdatedAtMillis
            )
            val syntheticDays = firstPass.days.map { (dateKey, count) ->
                DailyCountEntity(
                    userId = "verify_gate",
                    dateKey = dateKey,
                    count = count,
                    updatedAtMillis = firstPass.dayUpdatedAtMillis[dateKey] ?: 0L,
                    dailyTarget = firstPass.dayDailyTargets[dateKey] ?: 0,
                    lastSyncedCount = firstPass.dayLastSyncedCounts[dateKey] ?: -1L
                )
            }
            val syntheticCounters = firstPass.customCounters.map { c ->
                CustomCounterEntity(
                    id = c.id,
                    userId = "verify_gate",
                    name = c.name,
                    targetCount = c.targetCount,
                    currentCount = c.currentCount,
                    updatedAtMillis = c.updatedAtMillis,
                    lastSyncedCount = c.lastSyncedCount
                )
            }
            val reEncoded = encode(syntheticProfile, syntheticDays, syntheticCounters, firstPass.groups, firstPass.groupDailyLedger)
            val secondPass = decode(reEncoded)

            // Fix 322 Step 7: the group daily ledger must survive the
            // round-trip too.
            if (firstPass.groupDailyLedger != secondPass.groupDailyLedger) {
                return Result.failure(IllegalStateException("Backup restore-test gate failed: group daily ledger mismatch."))
            }

            // Round 1 P1-3: groups must survive the round-trip too (compared
            // as sorted JSON strings — order is preserved, but the comparison
            // should not depend on it).
            if (firstPass.groups.map { it.toString() }.sorted() != secondPass.groups.map { it.toString() }.sorted()) {
                return Result.failure(IllegalStateException("Backup restore-test gate failed: groups mismatch."))
            }
            if (firstPass.days.sortedBy { it.first } != secondPass.days.sortedBy { it.first }) {
                return Result.failure(IllegalStateException("Backup restore-test gate failed: daily counts mismatch."))
            }
            if (firstPass.dayUpdatedAtMillis != secondPass.dayUpdatedAtMillis) {
                return Result.failure(IllegalStateException("Backup restore-test gate failed: day updatedAtMillis mismatch."))
            }
            // R4-C9: per-day targets must survive the round-trip too.
            if (firstPass.dayDailyTargets != secondPass.dayDailyTargets) {
                return Result.failure(IllegalStateException("Backup restore-test gate failed: day dailyTarget mismatch."))
            }
            if (firstPass.dayLastSyncedCounts != secondPass.dayLastSyncedCounts) {
                return Result.failure(IllegalStateException("Backup restore-test gate failed: day baseline mismatch."))
            }
            if (firstPass.customCounters != secondPass.customCounters) {
                return Result.failure(IllegalStateException("Backup restore-test gate failed: custom counters mismatch."))
            }
            if (firstPass.displayNameUpdatedAtMillis != secondPass.displayNameUpdatedAtMillis ||
                firstPass.dailyTargetUpdatedAtMillis != secondPass.dailyTargetUpdatedAtMillis ||
                firstPass.remindersUpdatedAtMillis != secondPass.remindersUpdatedAtMillis ||
                firstPass.themeUpdatedAtMillis != secondPass.themeUpdatedAtMillis
            ) {
                return Result.failure(IllegalStateException("Backup restore-test gate failed: profile field stamps mismatch."))
            }
            if (firstPass.startedAtMillis != secondPass.startedAtMillis) {
                return Result.failure(IllegalStateException("Backup restore-test gate failed: startedAtMillis mismatch."))
            }
            // Round 7 Area A P3 (profile roundtrip): compare
            // the profile fields themselves, not only stamps —
            // name/target/reminders/theme loss passed the gate.
            // Absent fields re-encode as the synthetic defaults,
            // so compare against those defaults.
            val profileRoundTrips =
                secondPass.displayName ==
                    (firstPass.displayName ?: "Friend") &&
                secondPass.dailyTarget ==
                    (firstPass.dailyTarget ?: DuroodRepository.DEFAULT_DAILY_TARGET) &&
                secondPass.reminder1Hour == (firstPass.reminder1Hour ?: 18) &&
                secondPass.reminder1Minute == (firstPass.reminder1Minute ?: 0) &&
                secondPass.reminder2Hour == (firstPass.reminder2Hour ?: 21) &&
                secondPass.reminder2Minute == (firstPass.reminder2Minute ?: 0) &&
                secondPass.remindersEnabled ==
                    (firstPass.remindersEnabled ?: true) &&
                secondPass.themeMode == (firstPass.themeMode
                    ?: com.example.ui.theme.AppThemeMode.BLACK_AND_WHITE.storageKey)
            if (!profileRoundTrips) {
                return Result.failure(IllegalStateException("Backup restore-test gate failed: profile mismatch."))
            }
            Result.success(firstPass)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
