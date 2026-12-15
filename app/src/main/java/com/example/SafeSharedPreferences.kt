package com.example

import android.content.SharedPreferences

// Round 33 Area A F4: corrupt-typed prefs values read
// as the default for THAT read only, everywhere. A
// typed getter throws ClassCastException when the
// stored value is another type (a hand-edited or
// cross-version prefs file); Round 32 Area C guarded
// the announcement stores with these helpers, but the
// Area A stores (global stats cache read in VM init,
// reminder config, floating counter, widget token,
// bridge identity) still crashed on one corrupt
// value. The helpers now live here, shared, instead
// of inside AnnouncementManager. The next write of
// the same key overwrites the corrupt value.
internal fun SharedPreferences.safeGetStringSet(
    key: String
): Set<String> =
    runCatching { getStringSet(key, emptySet()) }
        .getOrNull() ?: emptySet()

internal fun SharedPreferences.safeGetString(
    key: String,
    default: String?
): String? =
    runCatching { getString(key, default) }
        .getOrDefault(default)

internal fun SharedPreferences.safeGetInt(
    key: String,
    default: Int
): Int =
    runCatching { getInt(key, default) }
        .getOrDefault(default)

internal fun SharedPreferences.safeGetLong(
    key: String,
    default: Long
): Long =
    runCatching { getLong(key, default) }
        .getOrDefault(default)

internal fun SharedPreferences.safeGetBoolean(
    key: String,
    default: Boolean
): Boolean =
    runCatching { getBoolean(key, default) }
        .getOrDefault(default)

internal fun SharedPreferences.safeGetFloat(
    key: String,
    default: Float
): Float =
    runCatching { getFloat(key, default) }
        .getOrDefault(default)

// Round 34 Area B F1: the preserving variants for
// OWED-state stores (pending-op ledger sets, pending
// invite / delete aux, daily ledger, baselines).
// Reading a corrupt-typed value as empty/default and
// letting the next read-modify-write overwrite the
// key silently destroyed the owed state the store
// exists to keep. These variants first try a
// lossless raw recovery through prefs.all (a set
// stored as one String is that one entry; a Long
// stored as an Int / numeric String is that Long);
// Round 35 Area B F4: a Number/Boolean where a
// String belongs is NOT recovered as its string
// form — "true"/"123" invented a pending rename /
// invite code / delete kind that replayed as real
// intent. Only a genuine String (or a one-element
// set holding one) reads back; anything else is
// corrupt. When the raw value cannot be recovered
// they
// preserve it verbatim aside under
// "<key>#corrupt_raw" (appended, bounded, never
// silently replaced) before returning the default,
// so a later write of the key overwrites only the
// corrupt slot, never the only copy of the raw
// value. The suffix form means the existing
// prefix-scan cleanups (pending values, backoffs,
// snapshots) reap the preserved copy with its key.
// Blocking writes instead was rejected per store:
// a corrupt registry / pending set would brick
// every later group write forever. The registry
// itself does not use these — its corrupt raw feeds
// the existing preserved-entries mechanism (see
// GroupRepository.readAllGroups).
internal const val CORRUPT_RAW_SUFFIX = "#corrupt_raw"

internal fun corruptRawKey(key: String): String =
    key + CORRUPT_RAW_SUFFIX

/** Raw stored value for [key], whatever its type. */
internal fun SharedPreferences.rawPrefValue(
    key: String
): Any? = runCatching { all[key] }.getOrNull()

// Round 35 Area B F6: the preserved copy is chunked
// across aside keys ("<key>#corrupt_raw", then
// "#corrupt_raw#2" .. "#8") instead of one value
// truncated at 262_144 chars — the old .take() cut
// the TAIL, so the newly appended raw (the one this
// call exists to save) was silently lost once the
// preserved copy neared the cap, and a single
// >256KB raw was preserved incomplete. Policy,
// explicit and bounded: at most
// CORRUPT_RAW_MAX_CHUNKS chunks of
// CORRUPT_RAW_CHUNK_CHARS (2M chars per key); when
// appending would exceed that, the OLDEST preserved
// entries drop first and the newest raw stays
// intact; only a single raw larger than the whole
// budget is head-kept at the budget (it already
// occupied that much prefs space in its own slot).
internal const val CORRUPT_RAW_CHUNK_CHARS = 262_144
internal const val CORRUPT_RAW_MAX_CHUNKS = 8

internal fun corruptRawChunkKey(key: String, index: Int): String =
    if (index == 0) {
        corruptRawKey(key)
    } else {
        corruptRawKey(key) + "#" + (index + 1)
    }

// Round 42 Area C (F2): preserve ONCE per raw
// fingerprint. Every corrupt read used to
// stringify, rejoin up to 8 chunks, substring-
// search and re-chunk the whole preserved copy —
// on frequent dispatched/tombstone checks too.
// A bounded marker (chunk count + last 16 raw
// fingerprints) short-circuits repeats; a partial
// chunk set (missing middle, oversized chunk,
// count mismatch) is refused whole, never
// silently joined; and a key that itself ends
// with the corrupt suffix escapes to a distinct
// base so its slot never collides with another
// key's preserved chunk.
internal fun corruptRawBase(key: String): String {
    // Round 43 Area A F1: judge only a bounded tail —
    // a corrupt mega key was regex-scanned whole on
    // every preserve/read. Real chunk suffixes are
    // "#corrupt_raw" plus at most a few digits.
    val tail = if (key.length <= 64) key else key.takeLast(64)
    return if (
        Regex("#corrupt_raw(#\\d+)?$").containsMatchIn(tail)
    ) {
        // Round 44 Area A F5: injective escape. The
        // old key + "#escaped" + suffix collided:
        // "x#corrupt_raw" escaped to the NORMAL base
        // of "x#corrupt_raw#escaped". The escaped
        // form now ends "#escaped", which no normal
        // base/chunk/marker ends with (they end
        // "#corrupt_raw", "#corrupt_raw#<n>" or
        // "#corrupt_raw#marker"), and the fixed
        // suffix keeps distinct escaped keys
        // distinct. Chunk/marker keys append after
        // it, staying out of the normal namespace.
        key + "#escaped" + CORRUPT_RAW_SUFFIX + "#escaped"
    } else {
        corruptRawKey(key)
    }
}

internal fun corruptRawChunkKeyFor(
    key: String,
    index: Int
): String =
    if (index == 0) corruptRawBase(key)
    else corruptRawBase(key) + "#" + (index + 1)

private fun corruptRawMarkerKey(key: String): String =
    corruptRawBase(key) + "#marker"

// Round 43 Area A F1 (+ Area C collision shape):
// the fingerprint is a FULL-content hash, streamed
// char by char into the digest with a reused buffer
// — no mega copy, no head/tail sample. Two distinct
// raw values that share a length and head/tail (the
// old sampled fingerprint) no longer collide and
// skip preservation. UTF-16 code units are fed
// directly, so even lone-surrogate differences hash
// distinctly. Blankness is judged in the same single
// pass, before any isBlank()/split() scan.
private fun hashCharsStreaming(
    value: String,
    digest: java.security.MessageDigest
): Boolean {
    var blank = true
    val buffer = ByteArray(8_192)
    var used = 0
    for (ch in value) {
        if (!ch.isWhitespace()) blank = false
        buffer[used++] = (ch.code ushr 8).toByte()
        buffer[used++] = ch.code.toByte()
        if (used == buffer.size) {
            digest.update(buffer)
            used = 0
        }
    }
    if (used > 0) digest.update(buffer, 0, used)
    return blank
}

private fun hexOf(bytes: ByteArray): String =
    bytes.joinToString("") { "%02x".format(it) }

/** Fingerprint + isBlank, one streaming pass. */
private fun corruptRawFingerprintAndBlank(
    repr: String
): Pair<String, Boolean> {
    val digest = java.security.MessageDigest
        .getInstance("SHA-256")
    val blank = hashCharsStreaming(repr, digest)
    return (repr.length.toString() + ":" +
        hexOf(digest.digest())) to blank
}

/**
 * Set fingerprint: order-independent full-content
 * hash. Every element is hashed streaming (length-
 * prefixed) and combined by XOR + bytewise sum, so
 * distinct sets — including ones differing only
 * beyond the preserved-repr entry cap — do not
 * collide. Returns fingerprint + all-blank.
 */
private fun corruptRawSetFingerprintAndBlank(
    raw: Set<*>
): Pair<String, Boolean> {
    val xorAcc = ByteArray(32)
    val sumAcc = ByteArray(32)
    var totalChars = 0L
    var allBlank = true
    for (item in raw) {
        val text = when (item) {
            is String -> item
            else -> item.toString()
        }
        totalChars += text.length
        val digest = java.security.MessageDigest
            .getInstance("SHA-256")
        // Round 44 Area A minor: type tag first —
        // {1} and {"1"} hashed identically, so a
        // re-corruption with the other type
        // short-circuited as a repeat.
        val typeTag = when (item) {
            is String -> "s"
            is Int -> "i"
            is Long -> "l"
            is Short -> "h"
            is Byte -> "b"
            is Boolean -> "z"
            is Float -> "f"
            is Double -> "d"
            is Char -> "c"
            else -> item?.javaClass?.name ?: "null"
        }
        hashCharsStreaming(typeTag, digest)
        // Length prefix: element boundaries matter.
        val len = text.length.toLong()
        digest.update(
            ByteArray(8) { i ->
                (len ushr (56 - i * 8)).toByte()
            }
        )
        if (!hashCharsStreaming(text, digest)) {
            allBlank = false
        }
        val hashed = digest.digest()
        for (i in hashed.indices) {
            xorAcc[i] = (xorAcc[i].toInt() xor
                hashed[i].toInt()).toByte()
            sumAcc[i] = (sumAcc[i] + hashed[i]).toByte()
        }
    }
    return ("set:" + raw.size + ":" + totalChars + ":" +
        hexOf(xorAcc) + hexOf(sumAcc)) to allBlank
}

// A legit marker is a chunk count plus at most 16
// fingerprints — well under this cap.
private const val CORRUPT_MARKER_MAX_CHARS = 4_096

// Round 45 Area A F6: marker format v2 ("v2:<count>"
// first line). Pre-45 markers carried fingerprints
// across evictions (pre-44) and across the
// alreadyPreserved / merged==existing re-marks, so
// a fingerprint could outlive the entry it named
// and short-circuit its re-preservation forever.
// An unversioned marker's fingerprints are
// therefore NOT trusted: the next preserve
// re-verifies presence against the preserved copy
// itself (alreadyPreserved) or re-preserves an
// evicted entry, then rewrites the marker as v2
// carrying only fingerprints verified under the
// eviction-invalidation regime. The unversioned
// chunk COUNT still guards partial sets below.
private const val CORRUPT_MARKER_V2_PREFIX = "v2:"

private fun readCorruptMarker(
    prefs: SharedPreferences,
    key: String
): Pair<Int?, List<String>> {
    val raw = prefs.safeGetString(
        corruptRawMarkerKey(key), null
    ) ?: return null to emptyList()
    // Round 43 Area A F1: length-judge first — a
    // corrupt mega marker was split() whole on every
    // preserve/read. Only a bounded prefix is parsed;
    // a legit marker fits whole, and a valid prefix
    // of a junk-appended marker still short-circuits.
    val bounded = if (raw.length <= CORRUPT_MARKER_MAX_CHARS) {
        raw
    } else {
        raw.take(CORRUPT_MARKER_MAX_CHARS)
    }
    val parts = bounded.split("\n")
    val first = parts.firstOrNull().orEmpty()
    val versioned = first.startsWith(CORRUPT_MARKER_V2_PREFIX)
    val count = if (versioned) {
        first.drop(CORRUPT_MARKER_V2_PREFIX.length)
            .toIntOrNull()
    } else {
        first.toIntOrNull()
    }
    return count to if (versioned) {
        parts.drop(1)
            .filter { it.length in 1..256 && it.isNotBlank() }
            .takeLast(16)
    } else {
        emptyList()
    }
}

/** Write a v2 marker: ACTUAL chunk-part count
 *  (Round 45 Area A F5 — the arithmetic count of
 *  the joined length bricked a set stored as
 *  small chunks: marker said 1, parts were 2, and
 *  every later read refused the set as partial)
 *  plus at most 16 fingerprints. */
private fun SharedPreferences.Editor.putCorruptMarker(
    key: String,
    chunkParts: Int,
    fingerprints: List<String>
): SharedPreferences.Editor = putString(
    corruptRawMarkerKey(key),
    (listOf(CORRUPT_MARKER_V2_PREFIX + chunkParts) +
        fingerprints.takeLast(16)).joinToString("\n")
)

/**
 * Round 46 Area A minor: may a chunk set whose
 * marker count disagrees with the parts present be
 * joined? Round 45 joined any SMALL-chunk mismatch
 * (the arithmetic marker undercounted a small-chunk
 * set: marker 1, parts 2) — but a small-chunk set
 * whose marker count EXCEEDS the parts present is
 * missing its tail: joining it and re-marking the
 * truncated copy as complete destroyed the only
 * evidence that more was preserved. Refuse that
 * direction whole (partial set, manual recovery);
 * the undercount direction (marker < parts, small
 * chunks) still joins and re-marks, and a
 * full-chunk mismatch refuses in both directions
 * exactly as before. Pure for tests.
 */
internal fun corruptChunkSetJoinable(
    markedCount: Int?,
    partLengths: List<Int>
): Boolean {
    if (partLengths.isEmpty()) return false
    if (markedCount == null ||
        markedCount == partLengths.size
    ) {
        return true
    }
    if (markedCount > partLengths.size) return false
    // Marker undercounts the parts present: only a
    // small-chunk set (never written by the chunked
    // writer) joins; a full-chunk set mismatching
    // its marker is partial/corrupt either way.
    return partLengths.dropLast(1)
        .any { it != CORRUPT_RAW_CHUNK_CHARS }
}

/** The whole preserved copy for [key], chunks rejoined.
 * A partial/oversized chunk set reads null. */
internal fun SharedPreferences.readPreservedCorruptRaw(
    key: String
): String? = readPreservedCorruptRawParts(key).first

/** [readPreservedCorruptRaw] plus the ACTUAL part
 *  count, so a re-mark can record it instead of
 *  deriving a count from the joined length
 *  (Round 45 Area A F5). */
private fun SharedPreferences.readPreservedCorruptRawParts(
    key: String
): Pair<String?, Int> {
    val (markedCount, _) = readCorruptMarker(this, key)
    val parts = ArrayList<String>()
    for (index in 0 until CORRUPT_RAW_MAX_CHUNKS) {
        val chunk = safeGetString(
            corruptRawChunkKeyFor(key, index), null
        )
        if (chunk == null) {
            // Gap: any later chunk = partial set.
            val laterPresent =
                (index + 1 until CORRUPT_RAW_MAX_CHUNKS)
                    .any {
                        safeGetString(
                            corruptRawChunkKeyFor(key, it),
                            null
                        ) != null
                    }
            if (laterPresent) return null to parts.size
            break
        }
        if (chunk.length > CORRUPT_RAW_CHUNK_CHARS) {
            return null to parts.size
        }
        parts.add(chunk)
    }
    if (parts.isEmpty()) return null to 0
    // Round 45 Area A F5 + Round 46 minor: see
    // corruptChunkSetJoinable — a small-chunk set
    // the marker UNDERCOUNTS joins and re-marks
    // with the actual part count; a set the marker
    // says should have MORE parts than are present
    // is missing its tail and refuses whole, small
    // chunks or not, instead of joining truncated
    // and re-marking it complete.
    if (!corruptChunkSetJoinable(
            markedCount, parts.map { it.length }
        )
    ) {
        return null to parts.size
    }
    return parts.joinToString("") to parts.size
}

/** Removes every preserved chunk for [key]. */
internal fun SharedPreferences.Editor.removeCorruptRaw(
    key: String
): SharedPreferences.Editor {
    for (index in 0 until CORRUPT_RAW_MAX_CHUNKS) {
        remove(corruptRawChunkKeyFor(key, index))
        remove(corruptRawChunkKey(key, index))
    }
    remove(corruptRawMarkerKey(key))
    return this
}

/**
 * Bounded preserved repr for a corrupt set: at most
 * 4,096 entries, each capped, joined within the
 * preserve budget. Small legit sets keep the exact
 * sorted-join form they always had.
 */
private fun boundedSetRepr(raw: Set<*>, maxChars: Int): String {
    val items = raw.asSequence()
        .take(4_096)
        .map { item ->
            val text = when (item) {
                is String -> item
                else -> item.toString()
            }
            if (text.length <= 4_096) text
            else text.take(4_096)
        }
        .sorted().toList()
    val builder = StringBuilder()
    for (item in items) {
        val extra = item.length +
            if (builder.isEmpty()) 0 else 1
        if (builder.length + extra > maxChars) {
            val room = maxChars - builder.length -
                if (builder.isEmpty()) 0 else 1
            if (room > 0) {
                if (builder.isNotEmpty()) builder.append('\n')
                builder.append(item.take(room))
            }
            break
        }
        if (builder.isNotEmpty()) builder.append('\n')
        builder.append(item)
    }
    if (raw.size > 4_096) {
        val note = "\n[+" + (raw.size - 4_096) + " more]"
        if (builder.length + note.length <= maxChars) {
            builder.append(note)
        }
    }
    return builder.toString()
}

/**
 * True when [repr] is already one preserved entry
 * in [existing] — judged WITHOUT concatenating
 * repr copies (Round 43 Area A F1: the old
 * startsWith(repr + "\n") / endsWith / in checks
 * copied a mega repr up to three times).
 */
private fun alreadyPreservedEntry(
    existing: String,
    repr: String
): Boolean {
    if (existing == repr) return true
    if (existing.startsWith(repr) &&
        existing.getOrNull(repr.length) == '\n'
    ) {
        return true
    }
    if (existing.endsWith(repr) &&
        existing.getOrNull(
            existing.length - repr.length - 1
        ) == '\n'
    ) {
        return true
    }
    var from = 0
    while (true) {
        val at = existing.indexOf(repr, from)
        if (at < 0) return false
        if (at > 0 && existing[at - 1] == '\n' &&
            existing.getOrNull(at + repr.length) == '\n'
        ) {
            return true
        }
        from = at + 1
    }
}

/** Round 44 Area A minor: chunk count for a
 *  preserved copy, arithmetically — chunked().size
 *  copied every chunk just to count them. */
internal fun corruptRawChunkCount(length: Int): Int =
    if (length <= 0) 0
    else (length - 1) / CORRUPT_RAW_CHUNK_CHARS + 1

internal fun SharedPreferences.preserveCorruptRaw(
    key: String,
    raw: Any?
) {
    if (raw == null) return
    runCatching {
        val maxChars = CORRUPT_RAW_CHUNK_CHARS *
            CORRUPT_RAW_MAX_CHUNKS
        // Round 43 Area A F1: fingerprint FIRST
        // (streaming, full-content, blank judged in
        // the same pass) and marker short-circuit
        // before any repr build / preserved-copy
        // join. A repeat corrupt read of a mega raw
        // now costs one streaming hash, no copies.
        val (fingerprint, blank) = when (raw) {
            is Set<*> -> corruptRawSetFingerprintAndBlank(raw)
            is String -> corruptRawFingerprintAndBlank(raw)
            else -> corruptRawFingerprintAndBlank(
                raw.toString()
            )
        }
        if (blank) return@runCatching
        val (_, marked) = readCorruptMarker(this, key)
        if (fingerprint in marked) return@runCatching
        val repr = when (raw) {
            is Set<*> -> boundedSetRepr(raw, maxChars)
            is String -> raw
            else -> raw.toString()
        }
        val (existing, existingParts) =
            readPreservedCorruptRawParts(key)
        if (existing == null) {
            // Partial chunk set present: refuse to
            // overwrite/join it; the partial copy
            // stays for manual recovery.
            val anyChunk =
                (0 until CORRUPT_RAW_MAX_CHUNKS).any {
                    safeGetString(
                        corruptRawChunkKeyFor(key, it), null
                    ) != null
                }
            if (anyChunk) return@runCatching
        }
        // Length pre-check: a repr over the whole
        // budget can never be an existing entry
        // (existing is capped at the budget), so the
        // entry search is skipped entirely.
        val alreadyPreserved = existing != null &&
            repr.length <= maxChars &&
            existing.length <= maxChars &&
            alreadyPreservedEntry(existing, repr)
        val editor = edit()
        if (alreadyPreserved) {
            // Record the fingerprint so the next
            // read short-circuits before any join.
            // Round 45 Area A F5/F6: ACTUAL part
            // count, v2 marker; `marked` holds only
            // v2-verified fingerprints, so a stale
            // pre-45 fingerprint is dropped here
            // instead of carried forward.
            editor.putCorruptMarker(
                key, existingParts, marked + fingerprint
            ).apply()
            return@runCatching
        }
        // Round 43 Area A F1: merged is built bounded
        // — the old existing + "\n" + repr copied a
        // mega repr whole, then take()d it down.
        // existing is capped at maxChars; only the
        // bounded head/suffix ever materialises.
        // Round 44 Area A F2: an evicting merge must
        // not leave the evicted entries' fingerprints
        // in the marker — a later re-corruption of
        // the same raw short-circuited on the stale
        // fingerprint, never re-preserved, and the
        // next write destroyed the only copy. Entry
        // boundaries inside a multi-line repr are
        // unknowable here, so eviction conservatively
        // invalidates every prior fingerprint (below):
        // a still-preserved entry re-marks through
        // the alreadyPreserved check on its next
        // corrupt read, an evicted one re-preserves.
        var evictedExisting = false
        val merged: String = when {
            existing.isNullOrBlank() -> {
                // No preserved copy stands, so no
                // marked fingerprint can be trusted.
                evictedExisting = true
                if (repr.length <= maxChars) repr
                else repr.take(maxChars)
            }
            repr.length >= maxChars -> {
                evictedExisting = true
                repr.take(maxChars)
            }
            existing.length + 1 + repr.length <= maxChars ->
                existing + "\n" + repr
            else -> {
                evictedExisting = true
                // Drop oldest entries until the newest
                // fits; search only the capped existing.
                val excess = existing.length + 1 +
                    repr.length - maxChars
                val cut = existing.indexOf('\n', excess)
                if (cut in excess until existing.length - 1) {
                    existing.substring(cut + 1) +
                        "\n" + repr
                } else {
                    repr
                }
            }
        }
        if (merged == existing) {
            // Already preserved (e.g. the bounded head
            // of an over-budget repr): record the
            // fingerprint so repeats short-circuit
            // before the preserved-copy join.
            if (existing != null) {
                // Actual parts + v2 (see above).
                editor.putCorruptMarker(
                    key, existingParts,
                    marked + fingerprint
                ).apply()
            }
            return@runCatching
        }
        val chunks = merged.chunked(CORRUPT_RAW_CHUNK_CHARS)
            .take(CORRUPT_RAW_MAX_CHUNKS)
        chunks.forEachIndexed { index, chunk ->
            editor.putString(
                corruptRawChunkKeyFor(key, index), chunk
            )
        }
        for (index in chunks.size until CORRUPT_RAW_MAX_CHUNKS) {
            editor.remove(corruptRawChunkKeyFor(key, index))
        }
        editor.putCorruptMarker(
            key, chunks.size,
            if (evictedExisting) {
                listOf(fingerprint)
            } else {
                marked + fingerprint
            }
        )
        editor.apply()
    }
}

// Round 43 Area A F1: preserving-getter caps,
// judged by length/size BEFORE any scan/copy.
// A legit numeric/boolean string (sign + digits,
// optional padding) fits in 64 chars; a legit set
// entry fits in 512 (the single-String branch's
// long-standing cap).
private const val PRESERVING_NUMERIC_MAX_CHARS = 64
private const val PRESERVING_SET_ENTRY_MAX_CHARS = 512
private const val PRESERVING_SET_MAX_EXAMINED = 8_192

internal fun SharedPreferences.safeGetStringSetPreserving(
    key: String
): Set<String> {
    runCatching { getStringSet(key, emptySet()) }
        .getOrNull()?.let { return it }
    // Absent key reads as the empty default above;
    // reaching here with a raw value means the typed
    // read threw (corrupt type) or stored null.
    val raw = rawPrefValue(key) ?: return emptySet()
    return when (raw) {
        // One owed entry stored as a bare String.
        // Length first: a mega string was blank-
        // scanned whole before the 512 cap judged it.
        is String -> if (raw.length <=
            PRESERVING_SET_ENTRY_MAX_CHARS &&
            raw.isNotBlank()
        ) {
            setOf(raw)
        } else {
            preserveCorruptRaw(key, raw)
            emptySet()
        }
        is Set<*> -> {
            // Bounded examination: the old branch
            // mapped/filtered the whole corrupt set,
            // stringifying and blank-scanning every
            // mega entry. Entries are length-judged
            // first; anything oversized, non-scalar
            // or beyond the examined cap is preserved
            // aside whole, and only the valid bounded
            // entries recover.
            val recovered = LinkedHashSet<String>()
            var examined = 0
            var corrupt = false
            for (item in raw) {
                if (examined >= PRESERVING_SET_MAX_EXAMINED) {
                    corrupt = true
                    break
                }
                examined++
                val text = when (item) {
                    is String -> item
                    is Number, is Boolean -> item.toString()
                    else -> null
                }
                if (text == null ||
                    text.length >
                    PRESERVING_SET_ENTRY_MAX_CHARS
                ) {
                    corrupt = true
                    continue
                }
                if (text.isNotBlank()) recovered.add(text)
            }
            if (corrupt) preserveCorruptRaw(key, raw)
            recovered
        }
        else -> {
            preserveCorruptRaw(key, raw)
            emptySet()
        }
    }
}

internal fun SharedPreferences.safeGetStringPreserving(
    key: String,
    default: String?
): String? {
    runCatching { getString(key, default) }
        .onSuccess { return it }
    val raw = rawPrefValue(key) ?: return default
    // Round 35 Area B F4: never invent a String from a
    // Number/Boolean ("true"/"123" replayed as a
    // pending rename, invite code or delete kind).
    // Only a one-element set holding a genuine String
    // recovers; everything else is preserved aside
    // and reads as the default.
    val recovered = (raw as? Set<*>)
        ?.singleOrNull() as? String
    if (recovered == null) preserveCorruptRaw(key, raw)
    return recovered ?: default
}

/**
 * Round 35 Area B F6: Float/Double recover as Long
 * only when integral and in range — 1.9 truncated
 * to 1 invented a stamp/counter that was never
 * stored. Integral types always recover exactly.
 */
internal fun Number.toLongLosslessOrNull(): Long? =
    when (this) {
        is Float, is Double -> {
            val value = toDouble()
            if (value.isFinite() && value % 1.0 == 0.0 &&
                value >= Long.MIN_VALUE.toDouble() &&
                value < 9223372036854775808.0
            ) {
                value.toLong()
            } else {
                null
            }
        }
        else -> toLong()
    }

internal fun SharedPreferences.safeGetLongPreserving(
    key: String,
    default: Long
): Long {
    runCatching { getLong(key, default) }
        .onSuccess { return it }
    val raw = rawPrefValue(key) ?: return default
    val recovered = when (raw) {
        is Number -> raw.toLongLosslessOrNull()
        // Length first: trim() copied/scanned a mega
        // corrupt string before any cap judged it.
        is String -> if (
            raw.length <= PRESERVING_NUMERIC_MAX_CHARS
        ) {
            raw.trim().toLongOrNull()
        } else {
            null
        }
        else -> null
    }
    if (recovered == null) preserveCorruptRaw(key, raw)
    return recovered ?: default
}

internal fun SharedPreferences.safeGetIntPreserving(
    key: String,
    default: Int
): Int {
    runCatching { getInt(key, default) }
        .onSuccess { return it }
    val raw = rawPrefValue(key) ?: return default
    val recovered = when (raw) {
        is Number -> raw.toLongLosslessOrNull()
            ?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }
            ?.toInt()
        is String -> if (
            raw.length <= PRESERVING_NUMERIC_MAX_CHARS
        ) {
            raw.trim().toIntOrNull()
        } else {
            null
        }
        else -> null
    }
    if (recovered == null) preserveCorruptRaw(key, raw)
    return recovered ?: default
}

internal fun SharedPreferences.safeGetBooleanPreserving(
    key: String,
    default: Boolean
): Boolean {
    runCatching { getBoolean(key, default) }
        .onSuccess { return it }
    val raw = rawPrefValue(key) ?: return default
    // Length first: trim()/lowercase() copied a mega
    // corrupt string before any cap judged it.
    val recovered = (raw as? String)
        ?.takeIf {
            it.length <= PRESERVING_NUMERIC_MAX_CHARS
        }
        ?.trim()?.lowercase()
        ?.let {
            when (it) {
                "true" -> true
                "false" -> false
                else -> null
            }
        }
    if (recovered == null) preserveCorruptRaw(key, raw)
    return recovered ?: default
}
