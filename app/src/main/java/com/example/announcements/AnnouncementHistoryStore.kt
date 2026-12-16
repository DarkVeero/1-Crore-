package com.example.announcements

import android.content.Context
import com.example.safeGetString
import com.example.preserveCorruptRaw
import com.example.CORRUPT_RAW_SUFFIX
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.json.JSONArray
import org.json.JSONObject

data class AnnouncementHistoryEntry(
    val announcement: AnnouncementItem,
    val recordedAtMillis: Long,
    val status: String
)

object AnnouncementHistoryStore {
    private const val PREFS_NAME = "one_crore_announcement_history_prefs"
    private const val MAX_HISTORY_ITEMS = 100
    // Round 3 Area C: tombstones are bounded (they were kept
    // forever). Past the cap the oldest drop — a re-created
    // announcement gets a new id and the poller hard-deletes the
    // doc in 30 days, so a very old tombstone guards nothing.
    internal const val MAX_TOMBSTONES = 200

    const val STATUS_SHOWN = "shown"
    const val STATUS_DISMISSED = "dismissed"
    const val STATUS_ACTED = "acted"
    const val STATUS_PUSHED = "pushed"
    // A-P3-4: cloud-only entries the user has never seen on this phone are
    // "received", not "shown" — nothing renders status text today, but the
    // data must not claim a show that never happened.
    const val STATUS_RECEIVED = "received"

    // Round 36 Area C (C6): history fields are validated
    // on read (and normalized before re-serialize). A
    // corrupt recordedAtMillis (future / Long.MAX_VALUE)
    // pinned its entry at the top of history forever;
    // a huge/unknown status re-serialized whole on
    // every write. Recorded-at is an arrival stamp: it
    // clamps to [0, now]. Status is the closed set this
    // store writes; anything else reads as RECEIVED
    // (never a show that may not have happened).
    internal fun boundedRecordedAtMillis(
        recordedAtMillis: Long,
        nowMillis: Long = System.currentTimeMillis()
    ): Long = recordedAtMillis.coerceIn(0L, maxOf(nowMillis, 0L))

    internal fun boundedHistoryStatus(status: String?): String =
        when (status?.trim()?.lowercase()) {
            STATUS_SHOWN -> STATUS_SHOWN
            STATUS_DISMISSED -> STATUS_DISMISSED
            STATUS_ACTED -> STATUS_ACTED
            STATUS_PUSHED -> STATUS_PUSHED
            STATUS_RECEIVED -> STATUS_RECEIVED
            else -> STATUS_RECEIVED
        }

    private fun AnnouncementHistoryEntry.bounded(
        nowMillis: Long = System.currentTimeMillis()
    ): AnnouncementHistoryEntry = copy(
        recordedAtMillis = boundedRecordedAtMillis(
            recordedAtMillis, nowMillis
        ),
        status = boundedHistoryStatus(status)
    )

    // Round 36 Area C (C6): absent vs present-corrupt
    // for a history slot. Before any overwrite, a
    // corrupt raw (wrong type, unparseable JSON) is
    // preserved aside — read-empty-then-write used to
    // destroy the only copy of the history.
    private fun preserveCorruptHistoryRaw(
        prefs: android.content.SharedPreferences,
        key: String
    ) {
        val raw = runCatching { prefs.all[key] }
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
        if (corrupt) prefs.preserveCorruptRaw(key, raw)
    }

    private fun putHistory(
        editor: android.content.SharedPreferences.Editor,
        prefs: android.content.SharedPreferences,
        key: String,
        entries: List<AnnouncementHistoryEntry>
    ) {
        preserveCorruptHistoryRaw(prefs, key)
        val arr = JSONArray()
        entries.forEach { entry ->
            val bounded = entry.bounded()
            arr.put(JSONObject().apply {
                put("announcement", bounded.announcement.toJsonObject())
                put("recordedAtMillis", bounded.recordedAtMillis)
                put("status", bounded.status)
            })
        }
        editor.putString(key, arr.toString())
    }

    private val _historyUpdates = MutableSharedFlow<String>(extraBufferCapacity = 128)
    val historyUpdates: SharedFlow<String> = _historyUpdates.asSharedFlow()

    // Fix R3-A-P3-2 (Round 3): ids the owner deleted, so an on-screen
    // popup for one can be dismissed at once. The FCM service has no
    // path to the ViewModel — this flow is it.
    // Round 42 Area C (F24): delete/pause bursts
    // must not drop — a retract burst past 32 lost
    // dismissals and left deleted popups on screen.
    private val _deletedAnnouncementIds = MutableSharedFlow<String>(extraBufferCapacity = 512)
    val deletedAnnouncementIds: SharedFlow<String> = _deletedAnnouncementIds.asSharedFlow()

    // Fix 118 (Round 6 S6-P3-2): a pause retract dismisses an on-screen
    // popup at once. Unlike the delete flow, NOTHING is purged — the
    // history entry stays (the doc still exists and reappears on unpause).
    private val _pausedAnnouncementIds = MutableSharedFlow<String>(extraBufferCapacity = 512)
    val pausedAnnouncementIds: SharedFlow<String> = _pausedAnnouncementIds.asSharedFlow()

    fun emitPausedAnnouncementId(announcementId: String) {
        if (announcementId.isBlank()) return
        _pausedAnnouncementIds.tryEmit(announcementId)
    }

    // Round 42 Area C (F3/F25): segmented user keys
    // like the frequency store; legacy keys
    // read-migrate once.
    internal fun historyKey(userId: String): String =
        "history_items_v2_" +
            AnnouncementFrequencyStore.userKeySegment(userId)

    private fun legacyHistoryKey(userId: String): String =
        "history_items_" +
            userId.trim().ifBlank { "default" }

    // Fix 147 (Round 9 L4-P1-4): local tombstones for deleted
    // announcements. The merge re-adds cloud-only entries, so without a
    // persistent tombstone a deleted announcement reappeared in history
    // on the next cloud refresh (and an expired one on the next app
    // start, from the stale persisted list). A DELETE tombstone is
    // never cleared — the poller's 30-day doc hard-delete is separate,
    // and a re-created announcement gets a new id, so a deleted id is
    // dead forever.
    // Round 5 Area C (P2): an EXPIRY tombstone is version-aware
    // ("id:version", the same entry shape as the dispatched guard).
    // Expiry is not deletion: the owner can edit the same doc and
    // extend its window, which mints a NEW version — the old bare-id
    // tombstone blocked that revival forever on every delivery path
    // (FCM service, handler, dispatcher, history record, merge), so
    // an extended announcement could never reach this phone again.
    // A versioned tombstone blocks only its own-or-older version; a
    // newer version flows. Bare entries (deletes, and expiry purges
    // written by older builds) stay permanent.
    internal fun tombstoneKey(userId: String): String =
        "history_tombstones_v2_" +
            AnnouncementFrequencyStore.userKeySegment(userId)

    private fun legacyTombstoneKey(userId: String): String =
        "history_tombstones_" +
            userId.trim().ifBlank { "default" }

    /** Raw tombstone entries: "id" (permanent delete) or
     * "id:version" (expiry; version may be 0 for an unstamped
     * expired copy — Round 6 Area C P3). */
    fun getTombstonedIds(context: Context, userId: String): Set<String> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Round 41 Area C (NEW6): versioned read —
        // corrupt entries filter before the cap.
        val current = OrderedIdListStore.read(
            prefs, tombstoneKey(userId), MAX_TOMBSTONES,
            versionedAnnouncementIds = true
        )
        val legacy = OrderedIdListStore.read(
            prefs, legacyTombstoneKey(userId),
            MAX_TOMBSTONES,
            versionedAnnouncementIds = true
        )
        if (legacy.isEmpty()) {
            return LinkedHashSet(current)
        }
        // Merge both (write-first paths may have
        // created the new key before migration).
        // Round 43 Area C: legacy is OLDER, current
        // newer — (current + legacy).takeLast kept
        // the legacy tail and evicted the newest
        // current tombstones past the cap, so a
        // just-deleted announcement resurrected.
        // Oldest-first order, cap drops oldest.
        // An entry in both keeps its CURRENT
        // (newer) position — last occurrence wins.
        val merged = (legacy + current)
            .asReversed().distinct().asReversed()
            .takeLast(MAX_TOMBSTONES)
        val editor = prefs.edit()
        OrderedIdListStore.write(
            editor, tombstoneKey(userId), merged,
            MAX_TOMBSTONES,
            versionedAnnouncementIds = true
        )
        editor.remove(legacyTombstoneKey(userId))
            .apply()
        return LinkedHashSet(merged)
    }

    // Round 13 Area C (P3-11): last-colon parse — an id with
    // ':' in it read back as its first segment, so its
    // tombstone never matched (see parseVersionedIdEntry).
    private fun tombstoneEntryId(entry: String): String =
        parseVersionedIdEntry(entry).first

    /**
     * -1 = permanent (bare id, a genuine delete); >= 0 = expiry
     * tombstone at that version. Round 6 Area C (P3): "id:0" is a
     * real expiry tombstone (the expired copy was unstamped), NOT
     * permanent — the old encoding wrote a bare id for it, so an
     * owner extension (any stamped newer version) was blocked
     * forever exactly like a delete.
     */
    private fun tombstoneEntryVersion(entry: String): Long =
        parseVersionedIdEntry(entry).second ?: -1L

    /**
     * Round 5 Area C (P2): does a tombstone block [announcementId] at
     * [versionMillis]? A permanent entry blocks every version. A
     * versioned (expiry) entry blocks its own-or-older version and
     * any unstamped copy (version 0 cannot prove it is the revival);
     * a strictly newer version is the owner's extension and flows.
     * Round 6 Area C (P3): that includes an unstamped expiry
     * ("id:0") — it blocks only unstamped copies, any stamped
     * version is newer and flows.
     */
    fun isTombstoneBlocking(
        entries: Set<String>,
        announcementId: String,
        versionMillis: Long
    ): Boolean = entries.asSequence()
        // Round 43 Area C: matching entries first,
        // wherever they sit — take(1_000) on set
        // order missed a tombstone past it and the
        // deleted announcement resurrected. Only
        // length-plausible entries parse (escaped
        // id at most doubles, plus ":version").
        .filter {
            it.length <= announcementId.length * 2 + 24
        }
        .any { entry ->
            if (tombstoneEntryId(entry) != announcementId) {
                false
            } else {
                val tombstoneVersion =
                    tombstoneEntryVersion(entry)
                tombstoneVersion < 0L ||
                    versionMillis <= tombstoneVersion
            }
        }

    // Round 53 Area C (F4): the recordedAt
    // value judged by the ONE stamp judge,
    // never raw optLong — a bare/quoted
    // +<now> String coerced fresh through
    // optLong while the cheap scan (now)
    // reads it 0, so the two disagreed on
    // the same slot. A Number keeps its
    // org.json reading (octal/hex already
    // Longs, 1e400/33-digit Doubles
    // saturate to Long.MAX like the cast
    // optLong makes, NaN is 0); a String
    // judges by parseBoundedStampText;
    // anything else is 0.
    internal fun recordedAtMillisValue(
        obj: org.json.JSONObject
    ): Long = OrderedIdListStore.stampValueOrZero(
        obj.opt("recordedAtMillis")
    )

    // Round 45 Area C: a history slot's recency,
    // structurally — the old substring scan for
    // "\"recordedAtMillis\"" ranked a stale slot
    // recent when its TITLE carried the text (or a
    // nested announcement field did), read a string
    // stamp as 0 though optLong coerces it in the
    // real parse, and overflowed on non-ASCII
    // digits. ASCII digits, string stamps coerced,
    // scan bounded by [maxScanChars].
    // Round 48 Area C: the stamp's OWN entry must
    // cheap-gate valid (storable canonical id +
    // a non-blank title or body, the
    // cheapCandidateAnnouncementId judge) before
    // its stamp ranks the slot — a fresh stamp on
    // an unstorable-id / blank entry ranked the
    // slot fresh whole, and 500 such slots (each
    // carrying stale valid ids) filled the 5,000
    // allKnown cap before a genuine fresh slot
    // behind them was ever processed. The scan
    // associates each recordedAtMillis with its
    // entry's announcement object, streaming
    // (mega title/body/id strings never copy:
    // title/body judge non-blank in place, the
    // id collects trimmed and bounded), last
    // duplicate key wins like org.json, and a
    // scan truncated inside an entry still
    // counts the fields already proven.
    // Round 49 Area C: structural validity is
    // judged cheaply in the same pass — a
    // missing comma/colon or an invalid
    // string escape made JSONArray(raw) throw
    // whole (zero ids from the slot) while
    // this scan still ranked the slot fresh,
    // so malformed slots processed ahead of
    // genuine fresh ones. A malformation
    // proven inside the scan limit ranks the
    // slot 0 (the real parse yields nothing
    // from it); a scan truncated before any
    // malformation still counts proven fields
    // (partial/unknown tiers, as before).
    internal fun cheapHistorySlotRecency(
        raw: String,
        nowMillis: Long,
        maxScanChars: Int = raw.length
    ): Long {
        if (raw.length > 4_000_000) return 0L
        val limit = minOf(
            raw.length, maxScanChars.coerceAtLeast(0)
        )
        var index = 0
        var best = 0L
        var malformed = false

        class EntryState {
            var stamp: Long? = null
            var id: String? = null
            var titleNonBlank = false
            var bodyNonBlank = false
        }

        // Round 50 Area C (F7): org.json's
        // lenient whitespace — a BOM and
        // //, /* */ and # comments between
        // tokens parse in JSONArray and yield
        // ids, while this scan ranked such a
        // genuine slot malformed/0 and it fell
        // to known-stale. Skip them like
        // JSONTokener.nextClean does; an
        // unterminated block comment in a
        // fully-scanned raw is malformed, a
        // truncated one merely unknown.
        fun skipWs() {
            while (index < limit) {
                val c = raw[index]
                when {
                    // Round 52 Area C (F4): org.json
                    // whitespace is tab/space/LF/CR
                    // only (+ comments); BOM is
                    // leading-only (handled before
                    // the first skip). NBSP/U+2028
                    // between tokens is malformed
                    // there — isWhitespace skipped
                    // both and ranked such a slot
                    // fresh while JSONArray threw.
                    // Round 53 Area C (F5): FF
                    // skips like org.json
                    // nextClean, and a // or #
                    // comment ends at CR too —
                    // both ranked a genuine slot
                    // malformed/0 while JSONArray
                    // parsed it whole.
                    // Round 54 Area C (F5):
                    // org.json whitespace is
                    // every char <= ' ' (VT/BS/
                    // BEL included), not the
                    // enumerated set.
                    c <= ' ' ->
                        index++
                    c == '#' ||
                        (c == '/' &&
                            index + 1 < limit &&
                            raw[index + 1] == '/') -> {
                        while (index < limit &&
                            raw[index] != '\n' &&
                            raw[index] != '\r'
                        ) {
                            index++
                        }
                    }
                    c == '/' &&
                        index + 1 < limit &&
                        raw[index + 1] == '*' -> {
                        var j = index + 2
                        var closed = false
                        while (j + 1 < limit) {
                            if (raw[j] == '*' &&
                                raw[j + 1] == '/'
                            ) {
                                closed = true
                                break
                            }
                            j++
                        }
                        if (closed) {
                            index = j + 2
                        } else {
                            index = limit
                            if (limit >= raw.length) {
                                malformed = true
                            }
                        }
                    }
                    else -> return
                }
            }
        }

        // String token at index (a quote): decoded
        // chars stream to [onChar]; true when the
        // closing quote was reached inside the
        // scan limit.
        fun scanString(
            onChar: (Char) -> Unit
        ): Boolean {
            // Round 50 Area C (F7): single-quoted
            // strings parse in org.json like
            // double-quoted ones.
            val quote = raw[index]
            index++ // opening quote
            while (index < limit) {
                val c = raw[index]
                when {
                    c == quote -> {
                        index++
                        return true
                    }
                    // Round 52 Area C (F4): raw
                    // LF/CR/tab/controls inside a
                    // string are ACCEPTED by
                    // Android org.json (nextString
                    // reads to the closing quote) —
                    // the Round 50/51 reject was the
                    // divergence: such a genuine
                    // slot ranked 0 while JSONArray
                    // yielded its ids. They fall
                    // through to the else branch.
                    c == '\\' -> {
                        if (index + 1 >= limit) {
                            index = limit
                            return false
                        }
                        val e = raw[index + 1]
                        if (e == 'u') {
                            if (index + 6 > limit) {
                                index = limit
                                return false
                            }
                            val code = raw.substring(
                                index + 2, index + 6
                            ).toIntOrNull(16)
                            if (code == null) {
                                malformed = true
                            }
                            onChar(
                                code?.toChar() ?: '\u0000'
                            )
                            index += 6
                        } else {
                            // Round 52 Area C (F4):
                            // ANY escape is accepted
                            // and yields the escaped
                            // char itself (\x -> x,
                            // \a -> a, \0 -> 0,
                            // \<space> -> space);
                            // only a bad \u hex still
                            // throws there.
                            onChar(
                                when (e) {
                                    'n' -> '\n'
                                    't' -> '\t'
                                    'r' -> '\r'
                                    'b' -> '\b'
                                    'f' -> '\u000C'
                                    else -> e
                                }
                            )
                            index += 2
                        }
                    }
                    else -> {
                        onChar(c)
                        index++
                    }
                }
            }
            // Unterminated string with the whole
            // raw scanned is malformed; truncated
            // by the allowance is merely unknown.
            if (limit >= raw.length) {
                malformed = true
            }
            return false
        }

        // Round 50 Area C (F7): an unquoted
        // literal token, org.json readLiteral
        // style — it ends at whitespace or a
        // structural delimiter (comments
        // included). True when any char was
        // consumed.
        fun scanLiteral(
            onChar: (Char) -> Unit
        ): Boolean {
            var any = false
            while (index < limit) {
                val c = raw[index]
                // Round 52 Area C (F4): an
                // unquoted literal ends ONLY at
                // {}[]/\\:,=;# space tab FF LF
                // CR — a\u00A0b is one whole id,
                // U+2028 likewise rides inside.
                // Round 54 Area C (F5): a
                // literal ends at c <= ' '
                // too (delimiter parity).
                if (c <= ' ' ||
                    c in "{}[]/\\:,=;#"
                ) {
                    break
                }
                onChar(c)
                any = true
                index++
            }
            return any
        }

        fun scanKey(): String? {
            if (index >= limit) return null
            val sb = StringBuilder()
            var tooLong = false
            fun collect(c: Char) {
                if (sb.length < 64) {
                    sb.append(c)
                } else {
                    tooLong = true
                }
            }
            if (raw[index] == '"' ||
                raw[index] == '\''
            ) {
                scanString { collect(it) }
            } else {
                // Unquoted key (org.json-lenient);
                // a bare true/false/null key is
                // no String name and throws there.
                if (!scanLiteral { collect(it) }) {
                    malformed = true
                    return null
                }
                if (!tooLong &&
                    // Round 52 Area C (F4):
                    // stringToValue judges
                    // true/false/null
                    // case-insensitively.
                    sb.toString().lowercase() in setOf(
                        "true", "false", "null"
                    )
                ) {
                    malformed = true
                    return null
                }
            }
            return if (tooLong) null else sb.toString()
        }

        // Object body loop shared by the entry
        // and announcement objects: [onField]
        // consumes each value. Strict grammar
        // (Round 49): key, colon, value, then
        // comma or closing brace — a missing
        // comma/colon or a trailing comma is
        // malformed, exactly where JSONArray
        // throws. Truncation at the scan limit
        // is unknown, never malformed.
        fun scanObjectFields(
            onField: (String?) -> Unit
        ) {
            index++ // '{'
            skipWs()
            if (index < limit && raw[index] == '}') {
                index++
                return
            }
            while (index < limit && !malformed) {
                skipWs()
                if (index >= limit) return
                val key = scanKey()
                if (malformed) return
                skipWs()
                if (index >= limit) return
                // Round 51 Area C (F4): org.json's
                // key separator is ':' or '=' with
                // an optional '>' —
                // {"announcement"={"id":"a1",...}}
                // parses there and yields ids,
                // while this scan ranked the slot
                // malformed/0.
                if (raw[index] != ':' &&
                    raw[index] != '='
                ) {
                    malformed = true
                    return
                }
                val equals = raw[index] == '='
                index++
                if (equals) {
                    skipWs()
                    if (index < limit &&
                        raw[index] == '>'
                    ) {
                        index++
                    }
                }
                onField(key)
                if (malformed) return
                skipWs()
                if (index >= limit) return
                when (raw[index]) {
                    // Round 51 Area C (F4): ';'
                    // separates fields like ','
                    // in org.json.
                    ',', ';' -> {
                        index++
                        skipWs()
                        if (index < limit &&
                            raw[index] == '}'
                        ) {
                            malformed = true
                            return
                        }
                    }
                    '}' -> {
                        index++
                        return
                    }
                    else -> {
                        malformed = true
                        return
                    }
                }
            }
        }

        // Skip one JSON value structurally,
        // validating its grammar (Round 49):
        // nested objects/arrays judge comma/
        // colon/bracket matching like the
        // entry level, strings judge escapes
        // via scanString. Depth-bounded — a
        // mega-nested value is malformed for
        // ranking (the real parse stack-
        // overflows on it), never a cheap-scan
        // crash. Bare literals stay lenient
        // (org.json reads them as strings);
        // the comma/brace after them is still
        // judged by the enclosing grammar.
        fun skipValue(depth: Int = 0) {
            skipWs()
            if (index >= limit || malformed) return
            if (depth > 128) {
                malformed = true
                return
            }
            when (raw[index]) {
                '"', '\'' -> scanString { }
                '{' -> scanObjectFields {
                    skipValue(depth + 1)
                }
                '[' -> {
                    index++
                    // Round 52 Area C (F4): array
                    // separators are UNNECESSARY in
                    // org.json — [1;], [1,,2] and
                    // [,1] all parse (extra
                    // separators yield NULLs), while
                    // an object trailing separator
                    // ({a:1;}) still throws. Skip
                    // separator runs around every
                    // element; a missing separator
                    // ([1 2]) stays malformed.
                    while (index < limit &&
                        !malformed
                    ) {
                        skipWs()
                        while (index < limit &&
                            raw[index] in ",;"
                        ) {
                            index++
                            skipWs()
                        }
                        if (index >= limit) return
                        if (raw[index] == ']') {
                            index++
                            return
                        }
                        skipValue(depth + 1)
                        if (malformed) return
                        skipWs()
                        if (index >= limit) return
                        when (raw[index]) {
                            ',', ';' -> Unit
                            ']' -> {
                                index++
                                return
                            }
                            else -> {
                                malformed = true
                                return
                            }
                        }
                    }
                }
                else -> {
                    // No value at all ({"a":}) is
                    // malformed, not an empty literal.
                    if (raw[index] in ",}]") {
                        malformed = true
                        return
                    }
                    scanLiteral { }
                }
            }
        }

        // recordedAtMillis value: numeric or
        // string-numeric, judged by the shared
        // bounded stamp parser in place; a
        // non-scalar is 0, like optLong.
        fun parseStampValue(): Long {
            skipWs()
            if (index >= limit) return 0L
            return when {
                raw[index] == '"' ||
                    raw[index] == '\'' -> {
                    val contentStart = index + 1
                    val complete = scanString { }
                    val contentEnd = if (complete) {
                        index - 1
                    } else {
                        limit
                    }
                    OrderedIdListStore
                        .parseBoundedStampSpan(
                            raw, contentStart,
                            contentEnd, true
                        ) ?: 0L
                }
                // Round 54 Area C (F4): a bare
                // literal stamp judges whole
                // whatever it starts with —
                // Nd-led ranked 0 here while
                // the parser reads it fresh;
                // ＋<now> / .<now> judge 0
                // like the parser.
                raw[index] !in "{[,}]" -> {
                    val start = index
                    scanLiteral { }
                    // Round 51 Area C (F4): a bare
                    // 0x<hex> literal is a Long in
                    // org.json (optLong reads the
                    // millis); the quoted twin
                    // above stays a String there
                    // and judges 0, so hex is
                    // allowed only on this branch.
                    OrderedIdListStore
                        .parseBoundedStampSpan(
                            raw, start, index, false,
                            allowBareLiteral = true
                        ) ?: 0L
                }
                else -> {
                    skipValue()
                    0L
                }
            }
        }

        // Trimmed id, collected bounded: a mega
        // padded id never copies whole, and an
        // id past the storable bound (or cut by
        // the scan limit) is no id at all.
        // Round 50 Area C (F7): an id/title/body
        // value may be single-quoted or an
        // unquoted literal (org.json reads both
        // as the String); a bare true/false/
        // null/number literal is no String in
        // the real parse and judges absent,
        // exactly like cheapCandidate-
        // AnnouncementId's `as? String`.
        fun literalStringValue(): String? {
            val sb = StringBuilder()
            var overlong = false
            val any = scanLiteral { c ->
                if (sb.length < 1_600) {
                    sb.append(c)
                } else {
                    overlong = true
                }
            }
            if (!any) {
                // No value at all ({"id":}) is
                // malformed, like skipValue.
                malformed = true
                return null
            }
            if (overlong) return null
            val text = sb.toString()
            if (text.lowercase() in
                setOf("true", "false", "null") ||
                // Round 51 Area C (F4): a bare
                // 0x<hex> literal is a Long in
                // org.json, no String id/title.
                // Round 52 Area C (F4): -0x10 is
                // a String id there (hex unsigned
                // only — the judge now agrees),
                // +123 likewise (a leading '+'
                // never starts a number literal),
                // and a bare octal 010 is a Long.
                ((text[0] in '0'..'9' ||
                    text[0] == '-') &&
                    OrderedIdListStore
                        .parseBoundedStampText(
                            text,
                            allowBareLiteral = true
                        ) != null)
            ) {
                return null
            }
            return text
        }

        fun parseIdValue(): String? {
            skipWs()
            if (index >= limit) return null
            if (raw[index] != '"' &&
                raw[index] != '\''
            ) {
                if (raw[index] in "{[") {
                    skipValue()
                    return null
                }
                return literalStringValue()
            }
            val sb = StringBuilder()
            var started = false
            var pendingWs = 0
            var overlong = false
            val complete = scanString { c ->
                when {
                    !started -> if (!c.isWhitespace()) {
                        started = true
                        sb.append(c)
                    }
                    c.isWhitespace() -> pendingWs++
                    sb.length + pendingWs + 1 > 1_600 ->
                        overlong = true
                    else -> {
                        repeat(pendingWs) {
                            sb.append(' ')
                        }
                        pendingWs = 0
                        sb.append(c)
                    }
                }
            }
            return if (!complete || overlong) {
                null
            } else {
                sb.toString()
            }
        }

        fun parseNonBlankValue(): Boolean {
            skipWs()
            if (index >= limit) return false
            if (raw[index] != '"' &&
                raw[index] != '\''
            ) {
                if (raw[index] in "{[") {
                    skipValue()
                    return false
                }
                return literalStringValue()
                    ?.isNotBlank() == true
            }
            var nonBlank = false
            scanString { c ->
                if (!c.isWhitespace()) nonBlank = true
            }
            return nonBlank
        }

        fun parseEntry(): EntryState {
            val entry = EntryState()
            scanObjectFields { key ->
                when (key) {
                    "announcement" -> {
                        // Last announcement wins.
                        entry.id = null
                        entry.titleNonBlank = false
                        entry.bodyNonBlank = false
                        skipWs()
                        if (index < limit &&
                            raw[index] == '{'
                        ) {
                            scanObjectFields { inner ->
                                when (inner) {
                                    "id" -> entry.id =
                                        parseIdValue()
                                    "title" ->
                                        entry.titleNonBlank =
                                            parseNonBlankValue()
                                    "body" ->
                                        entry.bodyNonBlank =
                                            parseNonBlankValue()
                                    else -> skipValue()
                                }
                            }
                        } else {
                            skipValue()
                        }
                    }
                    "recordedAtMillis" ->
                        entry.stamp = parseStampValue()
                    else -> skipValue()
                }
            }
            return entry
        }

        fun evaluate(entry: EntryState) {
            val stamp = entry.stamp ?: return
            if (stamp <= best) return
            val rawId = entry.id ?: return
            if (rawId.isEmpty()) return
            val id = MilestoneAnnouncementManager
                .canonicalMilestoneId(rawId) ?: rawId
            if (!OrderedIdListStore
                    .isStorableAnnouncementId(id)
            ) {
                return
            }
            if (!entry.titleNonBlank &&
                !entry.bodyNonBlank
            ) {
                return
            }
            best = stamp
        }

        // Round 52 Area C (F4): BOM leading only.
        if (index < limit && raw[index] == '\uFEFF') {
            index++
        }
        skipWs()
        if (index >= limit || raw[index] != '[') {
            return 0L
        }
        index++
        // Round 52 Area C (F4): array separators
        // are unnecessary in org.json — [entry;],
        // [entry,,entry] and [,entry] parse and
        // yield ids; this scan ranked them
        // malformed/0. A missing separator
        // between entries stays malformed, and
        // an object trailing separator ({a:1;})
        // still throws in scanObjectFields.
        while (index < limit && !malformed) {
            skipWs()
            while (index < limit &&
                raw[index] in ",;"
            ) {
                index++
                skipWs()
            }
            if (index >= limit) break
            if (raw[index] == ']') break
            if (raw[index] == '{') {
                evaluate(parseEntry())
            } else {
                skipValue()
            }
            if (malformed) break
            skipWs()
            if (index >= limit) break
            when (raw[index]) {
                ',', ';' -> Unit
                ']' -> break
                else -> malformed = true
            }
        }
        if (malformed) return 0L
        return boundedRecordedAtMillis(best, nowMillis)
    }

    // Round 46 Area C: fair per-slot scan
    // allowances under a total budget
    // (water-filling): every slot gets an equal
    // share, slots shorter than their share hand
    // the leftover to longer slots. Length-first
    // whole-slot scanning let 4_100 small stale
    // slots exhaust the 16M budget before a
    // larger recent slot was ever scanned.
    internal fun fairScanAllowances(
        lengths: List<Int>,
        budget: Int
    ): List<Int> {
        val allowances = IntArray(lengths.size)
        var remainingBudget = budget.coerceAtLeast(0)
        var pending = lengths.indices
            .filter { lengths[it] > 0 }
        while (pending.isNotEmpty() &&
            remainingBudget > 0
        ) {
            val share = remainingBudget / pending.size
            if (share <= 0) break
            val short = pending.filter {
                lengths[it] <= share
            }
            if (short.isEmpty()) {
                pending.forEach {
                    allowances[it] = share
                }
                break
            }
            short.forEach {
                allowances[it] = lengths[it]
                remainingBudget -= lengths[it]
            }
            pending = pending - short.toSet()
        }
        return allowances.toList()
    }

    // Round 46 Area C: slot priority — known
    // recent and PARTIAL-recent history (the
    // latter's allowance truncated the scan but
    // a real stamp was found inside it: the
    // larger recent slot behind thousands of
    // small stale ones) ranked together by
    // stamp (Round 47), then UNKNOWN history
    // (truncated, no stamp found: it may still
    // be recent) interleaved 1:1 with
    // tombstones, then known-stale history.
    // Unknown whole before tombstones would let
    // stale mega slots fill the id cap and lose
    // every tombstone; tombstones whole before
    // unknown (the Round 45 order) lost the
    // unscanned recent slot. Interleave bounds
    // both losses. Round 47 Area C: a partial
    // stamp ranks BY ITS STAMP against the
    // complete stamps, not below every complete
    // slot — 2_500 complete stale slots (2 ids
    // each) filled the 5_000-id cap whole and a
    // mega partial slot carrying a FRESH stamp
    // inside its allowance was never processed.
    // A later duplicate past the allowance
    // could still lower a partial stamp, so on
    // an exact tie the complete proof ranks
    // first; a genuinely fresher partial stamp
    // is evidence enough to outrank stale
    // complete slots.
    internal fun allKnownSlotOrder(
        knownRecent: List<Pair<String, Long>>,
        partialRecent: List<Pair<String, Long>>,
        unknown: List<String>,
        tombstones: List<String>,
        knownStale: List<String>
    ): List<String> {
        val out = mutableListOf<String>()
        out += (
            knownRecent.map {
                Triple(it.first, it.second, true)
            } + partialRecent.map {
                Triple(it.first, it.second, false)
            }
            ).sortedWith(
                compareByDescending<
                    Triple<String, Long, Boolean>
                    > { it.second }
                    .thenByDescending { it.third }
                    .thenBy { it.first }
            ).map { it.first }
        var i = 0
        while (i < unknown.size ||
            i < tombstones.size
        ) {
            if (i < unknown.size) out += unknown[i]
            if (i < tombstones.size) {
                out += tombstones[i]
            }
            i++
        }
        out += knownStale
        return out
    }

    /**
     * Round 30 Area C (P3): every announcement id this
     * phone still knows from history — entries and
     * tombstones, across all users on the device. The
     * pre-API-26 tray sweep has no channel identity, so
     * a legacy untagged hash-id tray copy can only be
     * cancelled by deriving its id from a persisted
     * copy; history is where a dispatched announcement
     * whose schedule-store copy was pruned still lives.
     */
    fun allKnownAnnouncementIds(context: Context): Set<String> {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val ids = mutableSetOf<String>()
        // Round 31 Area C (P3-4): each source is guarded
        // on its own — a corrupt value (a StringSet or
        // number where the JSON string belongs) threw
        // ClassCastException out of getString and aborted
        // the whole pre-26 tray sweep, so NO legacy copy
        // was cancelled. Corrupt = empty for that key
        // only; every other key still derives its ids.
        // Round 45 Area C: ONE prefs.all snapshot,
        // and NO alphabet examined bound — the old
        // sorted().take(2_000) never examined a
        // recent history_items_zzz slot behind
        // 2_000 history_items_a#### slots, so the
        // tray sweep missed its ids whole. Every
        // relevant slot is examined; priority is
        // recency under a total stamp-scan budget
        // (Round 46: fair per-slot allowance,
        // partial-recent and unknown tiers below —
        // the ranked list holds key + recency
        // only, raws are re-read from the snapshot
        // when their slot is processed).
        val snapshot = runCatching { prefs.all }
            .getOrDefault(emptyMap())
        val nowMillis = System.currentTimeMillis()
        val relevantKeys = snapshot.keys.filter { key ->
            CORRUPT_RAW_SUFFIX !in key &&
                (key.startsWith("history_items_") ||
                    key.startsWith("history_tombstones_"))
        }
        // Round 46 Area C: fair per-slot scan
        // allowance under the same 16M total
        // budget (see fairScanAllowances) — small
        // stale slots can no longer exhaust it
        // before a larger recent slot scans. A
        // slot whose allowance truncates its scan
        // (or past the 4M raw cap) is never
        // known-stale: with a stamp found inside
        // the allowance it is partial-recent,
        // without one UNKNOWN (see slot order).
        val historyKeys = relevantKeys
            .filter { it.startsWith("history_items_") }
            .sorted()
        val allowances = fairScanAllowances(
            historyKeys.map { key ->
                (snapshot[key] as? String)?.length ?: 0
            },
            budget = 16_000_000
        )
        // key to (recency, scanComplete)
        val rankedHistory = historyKeys
            .mapIndexed { index, key ->
                val raw = snapshot[key] as? String
                if (raw == null ||
                    raw.length > 4_000_000
                ) {
                    Triple(key, 0L, false)
                } else {
                    Triple(
                        key,
                        cheapHistorySlotRecency(
                            raw, nowMillis,
                            allowances[index]
                        ),
                        allowances[index] >= raw.length
                    )
                }
            }
        val knownRecent = rankedHistory
            .filter { it.third && it.second > 0L }
            .map { it.first to it.second }
        val partialRecent = rankedHistory
            .filter { !it.third && it.second > 0L }
            .map { it.first to it.second }
        val unknown = rankedHistory
            .filter { !it.third && it.second <= 0L }
            .map { it.first }
        val knownStale = rankedHistory
            .filter { it.third && it.second <= 0L }
            .map { it.first }
        val tombstoneKeys = relevantKeys
            .filter { it.startsWith("history_tombstones_") }
            .sorted()
        val slotOrder = allKnownSlotOrder(
            knownRecent, partialRecent, unknown,
            tombstoneKeys, knownStale
        )
        for (key in slotOrder) {
            if (ids.size >= 5_000) break
            // Round 37 Area C (F3): a preserved corrupt
            // copy is never a source (see the filter
            // above) — only exact user slots scan.
            when {
                key.startsWith("history_items_") -> {
                    val raw = snapshot[key] as? String
                        ?: continue
                    if (raw.length > 4_000_000) {
                        prefs.preserveCorruptRaw(key, raw)
                        continue
                    }
                    try {
                        val arr = JSONArray(raw)
                        // Round 44 Area C (F1): cheap
                        // validity gate + bounded
                        // stamps + dedupe before a
                        // candidate slot, parse until
                        // 500 VALID distinct ids.
                        // Round 45 Area C: every entry
                        // cheap-gates (no 5_000 head
                        // bound — the array is already
                        // materialised under the 4M raw
                        // cap, and a valid id behind
                        // 5_000 invalid entries was
                        // never read).
                        val copiesById = mutableMapOf<
                            String,
                            MutableList<Pair<Int, Long>>
                            >()
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i)
                                ?: continue
                            val annObj = obj.optJSONObject(
                                "announcement"
                            ) ?: continue
                            val id = OrderedIdListStore
                                .cheapCandidateAnnouncementId(
                                    annObj
                                ) ?: continue
                            val stamp =
                                boundedRecordedAtMillis(
                                    recordedAtMillisValue(
                                        obj
                                    ),
                                    nowMillis
                                )
                            copiesById.getOrPut(id) {
                                mutableListOf()
                            }.add(i to stamp)
                        }
                        val primaries = copiesById.entries
                            .map { (id, copies) ->
                                id to copies.sortedWith(
                                    compareByDescending<
                                        Pair<Int, Long>
                                        > { it.second }
                                        .thenByDescending {
                                            it.first
                                        }
                                )
                            }
                            .sortedWith(
                                compareByDescending<
                                    Pair<
                                        String,
                                        List<Pair<Int, Long>>
                                        >
                                    > {
                                    it.second.first().second
                                }.thenBy { it.first }
                            )
                        var validInSlot = 0
                        for ((_, copies) in primaries) {
                            if (validInSlot >= 500 ||
                                ids.size >= 5_000
                            ) break
                            for ((i, _) in copies) {
                                val annObj = arr
                                    .optJSONObject(i)
                                    ?.optJSONObject(
                                        "announcement"
                                    ) ?: continue
                                val parsedId =
                                    AnnouncementItem
                                        .fromJsonObject(annObj)
                                        ?.id
                                        ?.takeIf {
                                            it.isNotBlank()
                                        }
                                if (parsedId != null) {
                                    ids.add(parsedId)
                                    validInSlot++
                                    break
                                }
                            }
                        }
                    } catch (_: Exception) {
                        // Corrupted list: no ids to derive.
                        // Round 36 Area C (C6): preserve
                        // the raw before a later write
                        // overwrites the slot.
                        prefs.preserveCorruptRaw(key, raw)
                    }
                }
                key.startsWith("history_tombstones_") -> {
                    val rawValue = snapshot[key]
                        ?: continue
                    runCatching {
                        OrderedIdListStore.readRaw(
                            prefs, key, rawValue,
                            MAX_TOMBSTONES,
                            versionedAnnouncementIds = true
                        )
                    }
                        .getOrDefault(emptyList())
                        .map { tombstoneEntryId(it) }
                        .filter { it.isNotBlank() }
                        .forEach {
                            if (ids.size < 5_000) {
                                ids.add(it)
                            }
                        }
                }
            }
        }
        return ids
    }

    fun isTombstoned(
        context: Context,
        userId: String,
        announcementId: String,
        versionMillis: Long
    ): Boolean = isTombstoneBlocking(
        getTombstonedIds(context, userId), announcementId, versionMillis
    )

    /**
     * Round 5 Area C (P2): a blocked stale delivery must not take a
     * NEWER stored copy down with it. The delivery paths removed the
     * stored copy unconditionally, so a redelivered pre-expiry push
     * (v1) deleted the owner's extended v2 copy from the store and
     * re-marked the dispatched guard at v2 — the revival was blocked
     * by its own stale twin. Removal is right only for a permanent
     * tombstone, or when the stored copy is no newer than the
     * versioned tombstone that blocked the delivery.
     */
    fun shouldRemoveStoredCopyForTombstone(
        entries: Set<String>,
        announcementId: String,
        storedVersionMillis: Long?
    ): Boolean {
        val matching = entries.filter { tombstoneEntryId(it) == announcementId }
        if (matching.isEmpty()) return false
        if (matching.any { tombstoneEntryVersion(it) < 0L }) return true
        val storedVersion = storedVersionMillis ?: return true
        return storedVersion <= matching.maxOf { tombstoneEntryVersion(it) }
    }

    private fun addTombstone(
        context: Context,
        userId: String,
        announcementId: String,
        expiryVersionMillis: Long = 0L,
        isExpiryPurge: Boolean = false
    ) {
        AnnouncementStoreLock.withLock {
        // Round 37 Area C (F4): an id past the uniform
        // bound was never shown/stored (parser rejects
        // it), so no tombstone is owed for it.
        if (!OrderedIdListStore
                .isStorableAnnouncementId(announcementId)
        ) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Round 4 Area C (P3): ordered storage — past the cap the
        // OLDEST tombstone drops. The unordered StringSet evicted
        // an arbitrary one, possibly the delete that just landed.
        // Round 6 Area C (P3): an expiry purge ALWAYS writes the
        // versioned form — even at version 0 (unstamped expired
        // copy). The bare form is reserved for genuine deletes.
        // Round 14 Area C (P3-4): structured (escaped) entry —
        // a bare delete id ending in ":digits" ("a:123") used
        // to parse back as id "a" at version 123, so the
        // deleted announcement flowed again and "a" blocked.
        val entry = if (isExpiryPurge || expiryVersionMillis > 0L) {
            encodeVersionedIdEntry(
                announcementId, expiryVersionMillis.coerceAtLeast(0L)
            )
        } else {
            encodeVersionedIdEntry(announcementId, null)
        }
        OrderedIdListStore.addBounded(
            prefs, tombstoneKey(userId), entry, MAX_TOMBSTONES,
            versionedAnnouncementIds = true
        )
        }
    }

    fun recordAnnouncement(
        context: Context,
        userId: String,
        announcement: AnnouncementItem,
        status: String,
        recordedAtMillis: Long = System.currentTimeMillis()
    ) {
        AnnouncementStoreLock.withLock {
        if (!OrderedIdListStore
                .isStorableAnnouncementId(announcement.id)
        ) return
        // Fix 147 (Round 9 L4-P1-4): never re-record a tombstoned id —
        // a late FCM/scheduled delivery of a deleted announcement must
        // not resurrect it in history. Round 5 Area C (P2): version-
        // aware — a newer version than an expiry tombstone is the
        // owner's extension and records normally.
        if (isTombstoned(context, userId, announcement.id, announcement.updatedAtMillis)) return
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = getHistoryNewestFirst(appContext, userId)
        val previous = existing.firstOrNull { it.announcement.id == announcement.id }

        // Round 33 Area C (P4-3): a STALE redelivery
        // (older updatedAt than the stored copy) keeps
        // the previous recordedAt — max(previous, now)
        // bumped the entry to the top of history on
        // every stale re-push, though nothing about it
        // was new. Same-or-newer keeps the advance.
        val isStaleVersion = previous != null &&
            announcement.updatedAtMillis <
            previous.announcement.updatedAtMillis
        // Keep newer timestamp when upgrading status on an existing message,
        // or advance timestamp when newly received/shown/dismissed.
        val effectiveTimestamp = when {
            previous == null -> recordedAtMillis
            isStaleVersion -> previous.recordedAtMillis
            else -> maxOf(previous.recordedAtMillis, recordedAtMillis)
        }
        // Round 29 Area C (P3): a blank body means "body
        // unchanged" (a title-only newer version, or a
        // status re-record), never "resurrect the whole
        // previous copy". The old merge kept the previous
        // title/window/audience/button/updatedAtMillis
        // while advancing recordedAtMillis/status, so a
        // title-only edit never showed its new title. A
        // title-carrying version that is not older than
        // the stored one now wins every field it carries
        // and borrows only the previous body; a blank
        // title+body re-record (pure status upgrade) and
        // an older version keep the previous copy whole.
        // Round 32 Area C (P3-3): the version compare
        // guards BOTH branches, like the cloud merge —
        // a body-carrying STALE redelivery used to win
        // whole with no compare, reverting the newer
        // title/body in history, and its status landed
        // unconditionally over the newer entry's. A
        // strictly older version now keeps the previous
        // copy AND its status; only the winner (same-or-
        // newer) may move the status.
        val isStale = isStaleVersion
        val mergedItem = when {
            previous == null -> announcement
            isStale -> previous.announcement
            announcement.body.isNotBlank() -> announcement
            announcement.title.isBlank() -> previous.announcement
            else -> announcement.copy(body = previous.announcement.body)
        }
        val newEntry = AnnouncementHistoryEntry(
            announcement = mergedItem,
            // Round 36 Area C (C6): validated like the
            // read — a future/huge stamp or status
            // never lands in the store.
            recordedAtMillis = boundedRecordedAtMillis(
                effectiveTimestamp
            ),
            status = boundedHistoryStatus(
                if (isStale) previous!!.status else status
            )
        )

        val updated = (listOf(newEntry) + existing.filterNot { it.announcement.id == announcement.id })
            .sortedWith(
                compareByDescending<AnnouncementHistoryEntry> { it.recordedAtMillis }
                    .thenBy { it.announcement.id }
            )
            .take(MAX_HISTORY_ITEMS)

        val editor = prefs.edit()
        putHistory(editor, prefs, historyKey(userId), updated)
        editor.apply()
        _historyUpdates.tryEmit(userId)
        }
    }

    /**
     * Remove + tombstone. [isExpiryPurge] (or a positive
     * [expiryVersionMillis]) marks an EXPIRY purge (Round 5 Area C
     * P2): the tombstone is versioned, so a later owner extension
     * (newer version, same id) can still be delivered. Round 6
     * Area C (P3): an expiry purge of an UNSTAMPED copy passes
     * isExpiryPurge=true with version 0 and still gets the
     * versioned form — never the permanent bare id. The default
     * (neither) is a genuine delete — permanent.
     */
    fun removeAnnouncementById(
        context: Context,
        userId: String,
        announcementId: String,
        expiryVersionMillis: Long = 0L,
        isExpiryPurge: Boolean = false
    ) {
        AnnouncementStoreLock.withLock {
        if (announcementId.isBlank()) return
        // Fix R4-A-P3-5 (Round 4): emit the deleted id unconditionally.
        // The old code emitted only when a history entry was actually
        // removed, so a delete push arriving in the gap between a popup
        // going on screen and its history record being written never
        // dismissed the popup. The ViewModel collector only clears the
        // on-screen item on an id match, so an extra emit is harmless.
        _deletedAnnouncementIds.tryEmit(announcementId)
        // Fix 147 (Round 9 L4-P1-4): tombstone the id — every caller of
        // this function is a genuine delete/expired purge (owner delete,
        // server-marked deletedIds, FCM delete push, tray-tap rescue),
        // never a plain dismiss, so the id must never come back. Record
        // it even when no local entry exists (early return below) — the
        // entry may arrive from the cloud afterwards. Round 5 Area C
        // (P2): an expiry purge passes its version, so only that
        // version is dead; a delete (default) stays permanent.
        addTombstone(context, userId, announcementId, expiryVersionMillis, isExpiryPurge)
        val current = getHistoryNewestFirst(context, userId)
        val kept = current.filterNot { it.announcement.id == announcementId }
        if (kept.size == current.size) return
        val historyPrefs = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val editor = historyPrefs.edit()
        putHistory(editor, historyPrefs, historyKey(userId), kept)
        editor.apply()
        _historyUpdates.tryEmit(userId)
        }
    }

    // Round 43 Area C: parse one history slot with
    // a PRIORITY scan — past 500 stored entries the
    // arbitrary head was parsed and the newest
    // entries sitting past it never read. Stamp/id
    // reads are cheap: examine a bounded window,
    // keep the newest copy per id, full-parse only
    // the newest 500 candidates.
    private fun parseHistorySlot(
        prefs: android.content.SharedPreferences,
        key: String,
        rawValue: Any?,
        nowMillis: Long
    ): List<AnnouncementHistoryEntry> {
        if (rawValue == null) return emptyList()
        val raw = rawValue as? String
        if (raw == null) {
            prefs.preserveCorruptRaw(key, rawValue)
            return emptyList()
        }
        if (raw.isBlank()) return emptyList()
        if (raw.length > 4_000_000) {
            prefs.preserveCorruptRaw(key, raw)
            return emptyList()
        }
        return try {
            val arr = JSONArray(raw)
            if (arr.length() > 500) {
                prefs.preserveCorruptRaw(key, raw)
            }
            // Round 44 Area C (F1): cheap validity
            // gate before a candidate slot, dedupe
            // by canonical id, parse until 500
            // VALID entries — 500 newest invalid
            // entries (unstorable id, blank
            // title+body) hid every valid older
            // entry behind them, and the next write
            // persisted the loss. An older copy
            // stands in when the newest copy refuses
            // the full parse.
            // Round 45 Area C: no 5_000 head examined
            // bound — a valid entry at index 5_000
            // behind 5_000 invalid ones (raw under
            // the 4M cap) was never read and the
            // next write persisted its loss. The
            // array is already materialised whole
            // under the raw cap; cheap-gate all.
            val examined = arr.length()
            val copiesById =
                mutableMapOf<String, MutableList<Pair<Int, Long>>>()
            for (i in 0 until examined) {
                val obj = arr.optJSONObject(i) ?: continue
                val annObj = obj.optJSONObject(
                    "announcement"
                ) ?: continue
                val id = OrderedIdListStore
                    .cheapCandidateAnnouncementId(annObj)
                    ?: continue
                val stamp = boundedRecordedAtMillis(
                    recordedAtMillisValue(obj),
                    nowMillis
                )
                copiesById.getOrPut(id) { mutableListOf() }
                    .add(i to stamp)
            }
            val primaries = copiesById.entries.map { (id, copies) ->
                id to copies.sortedWith(
                    compareByDescending<Pair<Int, Long>> {
                        it.second
                    }.thenByDescending { it.first }
                )
            }.sortedWith(
                compareByDescending<
                    Pair<String, List<Pair<Int, Long>>>
                    > { it.second.first().second }
                    .thenBy { it.first }
            )
            buildList {
                for ((_, copies) in primaries) {
                    if (size >= 500) break
                    for ((i, stamp) in copies) {
                        val obj = arr.optJSONObject(i)
                            ?: continue
                        val annObj = obj.optJSONObject(
                            "announcement"
                        ) ?: continue
                        val item = AnnouncementItem
                            .fromJsonObject(annObj)
                            ?: continue
                        add(
                            AnnouncementHistoryEntry(
                                announcement = item,
                                recordedAtMillis = stamp,
                                status = boundedHistoryStatus(
                                    if (obj.has("status") &&
                                        !obj.isNull("status")
                                    ) {
                                        obj.opt("status")
                                            as? String
                                    } else {
                                        STATUS_SHOWN
                                    }
                                )
                            )
                        )
                        break
                    }
                }
            }
        } catch (_: Exception) {
            prefs.preserveCorruptRaw(key, raw)
            emptyList()
        } catch (_: StackOverflowError) {
            prefs.preserveCorruptRaw(key, raw)
            emptyList()
        }
    }

    fun getHistoryNewestFirst(
        context: Context,
        userId: String
    ): List<AnnouncementHistoryEntry> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Round 31 Area C (P3-4): getString itself throws
        // ClassCastException on a corrupt-typed value —
        // guard the read, not only the parse below.
        // Round 36 Area C (C6): absent vs present-corrupt
        // distinguished and the corrupt raw preserved
        // aside before any later overwrite; the read is
        // capped at MAX_HISTORY_ITEMS like the write (an
        // oversized stored list returned whole and
        // re-serialized on every read-modify-write), and
        // recordedAtMillis/status are validated (a
        // future/Long.MAX stamp pinned its entry on top
        // forever; a huge status rode every write).
        val key = historyKey(userId)
        val legacyKey = legacyHistoryKey(userId)
        val nowMillis = System.currentTimeMillis()
        val current = parseHistorySlot(
            prefs, key,
            runCatching { prefs.all[key] }.getOrNull(),
            nowMillis
        )
        val legacyRaw = if (legacyKey == key) {
            null
        } else {
            runCatching { prefs.all[legacyKey] }
                .getOrNull()
        }
        // Round 43 Area C (tombstone-merge twin):
        // legacy entries merge INTO current — read
        // only when current was absent before, so a
        // write-first current slot orphaned every
        // legacy entry. Newest copy per id wins
        // (current first on a tie), merged list
        // persists on the current key and the
        // legacy slot goes.
        val combined = if (legacyRaw == null) {
            current
        } else {
            val legacy = parseHistorySlot(
                prefs, legacyKey, legacyRaw, nowMillis
            )
            val merged = (current + legacy)
                .sortedWith(
                    compareByDescending<
                        AnnouncementHistoryEntry
                        > { it.recordedAtMillis }
                        .thenBy { it.announcement.id }
                )
                .distinctBy { it.announcement.id }
                .take(MAX_HISTORY_ITEMS)
            val editor = prefs.edit()
            putHistory(editor, prefs, key, merged)
            editor.remove(legacyKey).apply()
            return merged
        }
        return combined.sortedWith(
            compareByDescending<AnnouncementHistoryEntry> {
                it.recordedAtMillis
            }.thenBy { it.announcement.id }
        )
            // Round 18 Area C (P3-6): a corrupted persisted
            // list can carry the same id twice — the
            // history LazyColumn keys by id and crashes on
            // duplicate keys. Newest copy wins.
            .distinctBy { it.announcement.id }
            .take(MAX_HISTORY_ITEMS)
    }

    // Fix 147 (Round 9 L4-P1-4): persist a merged (pruned) history.
    // The merge used to live in memory only — expired/deleted entries
    // it dropped came back on the next app start, because the persisted
    // list still held them. The ViewModel calls this after every merge.
    // Fix 240 (2 Dec 2026): saveHistory used to write + emit on EVERY
    // call, even when the list had not changed. Fix 147 made the
    // ViewModel persist the merged history after every refresh, and the
    // ViewModel's historyUpdates collector answers every emit with
    // another refresh — so one refresh fed the next forever: merge →
    // save → emit → refresh → merge → save → emit …, a tight loop on
    // the main thread that never drew a frame (white screen + ANR after
    // sign-in; code 42 proved the freeze is inside the P1s). An emit
    // must mean the history CHANGED: when the serialized list is
    // identical to the persisted one, skip the write and the emit. The
    // merge is idempotent (a cloud-only entry is stamped once, later
    // merges keep its recorded time), so a no-change refresh ends the
    // loop after one confirming pass, and a real change still persists
    // + notifies exactly once.
    fun saveHistory(context: Context, userId: String, entries: List<AnnouncementHistoryEntry>) {
        AnnouncementStoreLock.withLock {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val arr = JSONArray()
        // Round 43 Area C: sort/dedupe before the
        // cap — take(500) on an arbitrary head
        // dropped the newest entries past it.
        entries
            // Round 36 Area C (C6): never re-serialize an
            // unvalidated stamp/status (see bounded()).
            .map { it.bounded() }
            .sortedWith(
                compareByDescending<AnnouncementHistoryEntry> { it.recordedAtMillis }
                    .thenBy { it.announcement.id }
            )
            // Round 18 Area C (P3-6): never persist duplicate
            // ids (see getHistoryNewestFirst).
            .distinctBy { it.announcement.id }
            .take(MAX_HISTORY_ITEMS)
            .forEach { entry ->
                val obj = JSONObject().apply {
                    put("announcement", entry.announcement.toJsonObject())
                    put("recordedAtMillis", entry.recordedAtMillis)
                    put("status", entry.status)
                }
                arr.put(obj)
            }
        val newRaw = arr.toString()
        // Round 31 Area C (P3-4): a corrupt-typed stored
        // value reads as "different" and is overwritten
        // with the good list, never a ClassCastException.
        val storedRaw = runCatching {
            prefs.safeGetString(historyKey(userId), null)
        }.getOrNull()
        if (storedRaw == newRaw) return
        // Round 36 Area C (C6): a present-corrupt slot
        // is preserved aside before this overwrite.
        preserveCorruptHistoryRaw(prefs, historyKey(userId))
        prefs.edit().putString(historyKey(userId), newRaw).apply()
        _historyUpdates.tryEmit(userId)
        }
    }

    // Round 33 Area C (P4-2): expiry judged plainly —
    // now past the end. Open-ended is Long.MAX_VALUE
    // (the parser's absent-end sentinel; the JSON read
    // defaults absent to MAX too), so end == 0 has no
    // legitimate meaning: it is the parser's fail-closed
    // malformed-end expiry. The old guards required
    // endAtMillis > 0, so a malformed-end entry with no
    // start was never eligible to show yet never pruned
    // either — a zombie the merge kept forever. It now
    // expires like any past end (milestone exemption
    // at each call site unchanged).
    private fun AnnouncementItem.isExpiredAt(
        nowMillis: Long
    ): Boolean = nowMillis > endAtMillis

    fun mergeWithCloudAnnouncements(
        localEntries: List<AnnouncementHistoryEntry>,
        cloudAnnouncements: List<AnnouncementItem>?,
        tombstonedIds: Set<String> = emptySet(),
        nowMillis: Long = System.currentTimeMillis()
    ): List<AnnouncementHistoryEntry> {
        if (cloudAnnouncements == null) {
            // Fix 147 (Round 9 L4-P1-4): even with no cloud data, an
            // offline refresh must prune tombstoned ids and expired
            // non-milestone entries — otherwise a deleted announcement
            // resurfaces offline from the stale persisted list. (An entry
            // pruned here on a stale local end date comes back as
            // RECEIVED on the next successful cloud fetch, if the cloud
            // window was actually extended.)
            return localEntries
                .filterNot { entry ->
                    val id = entry.announcement.id
                    // Round 5 Area C (P2): version-aware — an extended
                    // (newer-version) copy survives an expiry tombstone.
                    isTombstoneBlocking(
                        tombstonedIds, id, entry.announcement.updatedAtMillis
                    ) ||
                        (!MilestoneAnnouncementManager.isMilestoneAnnouncementId(id) &&
                            // Round 18 Area C (P2-1): expiry applies
                            // to pending work too — the timer
                            // deletes from everywhere, history
                            // included. Round 17 kept expired
                            // pending entries forever (flags never
                            // cleared here, so they never pruned).
                            // The schedule store still holds the
                            // pending item itself for its late
                            // publish; only the history entry goes.
                            entry.announcement.isExpiredAt(nowMillis))
                }
                .sortedWith(
                    compareByDescending<AnnouncementHistoryEntry> { it.recordedAtMillis }
                        .thenBy { it.announcement.id }
                )
                // Round 18 Area C (P3-6): duplicate ids in a
                // corrupted local list crash the keyed
                // LazyColumn — newest copy wins.
                .distinctBy { it.announcement.id }
                .take(MAX_HISTORY_ITEMS)
        }

        // Round 31 Area C (P3-3): duplicate cloud ids keep
        // the NEWEST copy by updatedAtMillis — first-wins
        // let a stale first copy shadow the owner's newer
        // correction sitting second in the list. A tie
        // keeps the first copy (stable).
        val distinctCloud = buildList {
            val indexById = mutableMapOf<String, Int>()
            // Round 43 Area C: dedupe newest-per-id
            // over the whole materialised list; a
            // head cap hid the newest copy past 500.
            cloudAnnouncements.forEach { item ->
                if (item.id.isBlank()) return@forEach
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
        val cloudIds = distinctCloud.map { it.id }.toSet()
        // Round 42 Area C (F24): map lookup, never
        // O(local x cloud) first{} scans.
        val cloudById = distinctCloud.associateBy { it.id }

        val keptLocal = buildList {
            val seenLocalIds = mutableSetOf<String>()
            // Round 43 Area C: newest-first before
            // dedupe/cap, never an arbitrary head.
            localEntries.sortedWith(
                compareByDescending<
                    AnnouncementHistoryEntry
                    > { it.recordedAtMillis }
                    .thenBy { it.announcement.id }
            ).forEach { entry ->
                val id = entry.announcement.id
                if (id.isBlank() || !seenLocalIds.add(id)) return@forEach
                // Fix 147 (Round 9 L4-P1-4): a tombstoned id never stays,
                // even if it is still in the cloud list (a delete push
                // may arrive after the cloud fetch that listed it).
                // Round 5 Area C (P2): judged at the LOCAL entry's
                // version — an expiry-tombstoned v1 entry drops, and
                // the owner's extended v2 cloud copy re-enters below
                // as RECEIVED instead of inheriting the v1 status.
                if (isTombstoneBlocking(
                        tombstonedIds, id, entry.announcement.updatedAtMillis
                    )
                ) return@forEach
                val isMilestone = MilestoneAnnouncementManager.isMilestoneAnnouncementId(id)
                if (isMilestone) {
                    add(entry)
                } else if (entry.announcement.isPendingWork &&
                    id !in cloudIds
                ) {
                    // Round 17 Area C (P2-2): a local pending
                    // announcement (unpublished / re-push owed)
                    // with NO cloud copy yet is kept verbatim —
                    // the merge is persisted, so dropping it
                    // deleted the owner's unsent announcement
                    // from history permanently. A tombstone
                    // above still wins (explicit delete).
                    // Round 18 Area C (P2-1): but only while it
                    // is truly unpublished AND unexpired. The
                    // old branch ran before the cloud/expiry
                    // checks, so once the publish landed the
                    // stale pending copy (flags never updated
                    // here) shadowed every cloud correction
                    // forever and never expiry-pruned. With a
                    // cloud copy present the branch below wins
                    // (content + cleared flags); an expired
                    // pending entry prunes like any other —
                    // the schedule store still holds the item
                    // for its late publish.
                    if (!entry.announcement.isExpiredAt(nowMillis)) {
                        add(entry)
                    }
                } else if (id in cloudIds) {
                    // Fix 113 (Round 6 P2-4): the cloud copy's content wins
                    // after a correction — keep only the local status and
                    // recorded time, so a user who saw v1 does not keep
                    // reading the superseded title/body in history.
                    val cloudItem = cloudById.getValue(id)
                    // Round 30 Area C (P3): version-compare
                    // like the record path — a stale cloud
                    // fetch (v1) reverted a newer local copy
                    // (v2 title/body) wholesale. The newer
                    // updatedAtMillis wins; a tie keeps the
                    // cloud-wins correction behaviour above.
                    val versionWinner = if (
                        entry.announcement.updatedAtMillis >
                        cloudItem.updatedAtMillis
                    ) {
                        entry.announcement
                    } else {
                        cloudItem
                    }
                    val loser = if (versionWinner === entry.announcement) {
                        cloudItem
                    } else {
                        entry.announcement
                    }
                    // Round 31 Area C (P3-3): the record
                    // path's borrow-body rule applies here
                    // too — a title-only newer version (blank
                    // body = "body unchanged") erased the
                    // stored body in history because the
                    // merge took the winner whole. The
                    // winner keeps its title/window/audience
                    // and borrows only the loser's body.
                    // Pending flags clear on the winner: a
                    // cloud copy exists, so this history
                    // entry is not unpublished work (the
                    // schedule store still holds the pending
                    // item itself for its late publish);
                    // carrying the flags made the entry
                    // expiry-proof and shadowed corrections.
                    val winner = versionWinner.copy(
                        // Round 53 Area A (F1): borrow
                        // judged after the clean — a
                        // controls-only winner body is
                        // blank and borrows the loser's.
                        body = firstCleanMultilineString(
                            versionWinner.body, loser.body
                        ).orEmpty(),
                        cloudPublished = true,
                        needsRepush = false,
                        pendingOwnerUserId = ""
                    )
                    // Fix 128 (Round 8 A-P3-3 + owner decision 13:21 PKT
                    // Nov 30): an expired announcement leaves Messages
                    // History on expiry — the timer deletes from EVERYWHERE
                    // including history. Milestones have no timer and are
                    // never dropped here. (This reverses Fix 117's full
                    // archive for expired entries only.)
                    // Round 30: expiry judged on the WINNER —
                    // a newer local extension survives a
                    // stale expired cloud copy, and a newer
                    // local copy that itself expired prunes.
                    if (winner.isExpiredAt(nowMillis)) return@forEach
                    add(entry.copy(announcement = winner))
                }
            }
        }
        val keptIds = keptLocal.map { it.announcement.id }.toSet()

        val cloudOnlyEntries = distinctCloud
            .filter { it.id !in keptIds }
            // Fix 147 (Round 9 L4-P1-4): a tombstoned id is never re-added
            // from the cloud — the merge used to resurrect deleted
            // announcements on the next refresh. Round 5 Area C (P2):
            // version-aware — a cloud copy newer than an expiry
            // tombstone is the owner's extension and re-enters.
            .filter {
                !isTombstoneBlocking(tombstonedIds, it.id, it.updatedAtMillis)
            }
            // Fix 128 (Round 8 A-P3-3): an expired announcement must not
            // appear in history as RECEIVED either — the timer deletes it
            // from EVERYWHERE. Milestones are exempt (no timer).
            .filter { MilestoneAnnouncementManager.isMilestoneAnnouncementId(it.id) || !it.isExpiredAt(nowMillis) }
            .map { item ->
                AnnouncementHistoryEntry(
                    announcement = item,
                    // Fix 169 (Round 10 L4-P3-3): stamp ARRIVAL time
                    // (nowMillis — when this phone first learned of the
                    // announcement), not the announcement's start date.
                    // The old startAtMillis stamp was there only because
                    // the merge lived in memory only: stamping "now"
                    // would have re-stamped on every refresh and the
                    // entry would never age. Fix 147 (Round 9 L4-P1-4)
                    // persists the merged list via saveHistory(), so a
                    // cloud-only entry is stamped exactly once — on its
                    // first merge — and later merges keep it as a local
                    // entry with its recorded time intact. A cloud-only
                    // entry now sorts newest-first by arrival, instead
                    // of being buried under entries that merely started
                    // earlier.
                    recordedAtMillis = nowMillis,
                    status = STATUS_RECEIVED
                )
            }

        return (keptLocal + cloudOnlyEntries)
            .sortedWith(
                compareByDescending<AnnouncementHistoryEntry> { it.recordedAtMillis }
                    .thenBy { it.announcement.id }
            )
            .take(MAX_HISTORY_ITEMS)
    }

    fun resetForTest(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }
}
