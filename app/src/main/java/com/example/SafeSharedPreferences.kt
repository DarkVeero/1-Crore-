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
internal fun corruptRawBase(key: String): String =
    if (Regex("#corrupt_raw(#\\d+)?$").containsMatchIn(key)) {
        key + "#escaped" + CORRUPT_RAW_SUFFIX
    } else {
        corruptRawKey(key)
    }

internal fun corruptRawChunkKeyFor(
    key: String,
    index: Int
): String =
    if (index == 0) corruptRawBase(key)
    else corruptRawBase(key) + "#" + (index + 1)

private fun corruptRawMarkerKey(key: String): String =
    corruptRawBase(key) + "#marker"

private fun corruptRawFingerprint(repr: String): String {
    val sample = if (repr.length <= 16_384) {
        repr
    } else {
        repr.take(8_192) + repr.takeLast(8_192)
    }
    val digest = java.security.MessageDigest
        .getInstance("SHA-256")
        .digest(sample.toByteArray(Charsets.UTF_8))
    return repr.length.toString() + ":" +
        digest.joinToString("") { "%02x".format(it) }
            .take(32)
}

private fun readCorruptMarker(
    prefs: SharedPreferences,
    key: String
): Pair<Int?, List<String>> {
    val raw = prefs.safeGetString(
        corruptRawMarkerKey(key), null
    ) ?: return null to emptyList()
    val parts = raw.split("\n")
    return parts.firstOrNull()?.toIntOrNull() to
        parts.drop(1).filter { it.isNotBlank() }
            .takeLast(16)
}

/** The whole preserved copy for [key], chunks rejoined.
 * A partial/oversized chunk set reads null. */
internal fun SharedPreferences.readPreservedCorruptRaw(
    key: String
): String? {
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
            if (laterPresent) return null
            break
        }
        if (chunk.length > CORRUPT_RAW_CHUNK_CHARS) {
            return null
        }
        parts.add(chunk)
    }
    if (parts.isEmpty()) return null
    if (markedCount != null && markedCount != parts.size) {
        return null
    }
    return parts.joinToString("")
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

internal fun SharedPreferences.preserveCorruptRaw(
    key: String,
    raw: Any?
) {
    if (raw == null) return
    runCatching {
        val maxChars = CORRUPT_RAW_CHUNK_CHARS *
            CORRUPT_RAW_MAX_CHUNKS
        val repr = when (raw) {
            is Set<*> -> {
                // Bounded scan: a mega set never
                // stringifies/sorts whole per read.
                val items = raw.asSequence()
                    .take(4_096)
                    .map { it.toString().take(4_096) }
                    .sorted().toList()
                val joined = items.joinToString("\n")
                if (raw.size > 4_096) {
                    joined + "\n[+" +
                        (raw.size - 4_096) + " more]"
                } else joined
            }
            is String -> raw
            else -> raw.toString()
        }
        if (repr.isBlank()) return@runCatching
        val fingerprint = corruptRawFingerprint(repr)
        val (_, marked) = readCorruptMarker(this, key)
        if (fingerprint in marked) return@runCatching
        val existing = readPreservedCorruptRaw(key)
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
        val alreadyPreserved = existing != null &&
            existing.length <= maxChars &&
            (existing == repr ||
                existing.startsWith(repr + "\n") ||
                existing.endsWith("\n" + repr) ||
                ("\n" + repr + "\n") in existing)
        val editor = edit()
        if (alreadyPreserved) {
            // Record the fingerprint so the next
            // read short-circuits before any join.
            val chunks = existing!!.chunked(
                CORRUPT_RAW_CHUNK_CHARS
            ).size
            editor.putString(
                corruptRawMarkerKey(key),
                (listOf(chunks.toString()) +
                    (marked + fingerprint).takeLast(16))
                    .joinToString("\n")
            ).apply()
            return@runCatching
        }
        var merged = when {
            existing.isNullOrBlank() -> repr
            else -> existing + "\n" + repr
        }
        if (merged.length > maxChars) {
            merged = if (repr.length >= maxChars) {
                repr.take(maxChars)
            } else {
                val excess = merged.length - maxChars
                val cut = merged.indexOf('\n', excess)
                if (cut in 0 until merged.length - repr.length) {
                    merged.substring(cut + 1)
                } else {
                    repr
                }
            }
        }
        if (merged == existing) return@runCatching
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
        editor.putString(
            corruptRawMarkerKey(key),
            (listOf(chunks.size.toString()) +
                (marked + fingerprint).takeLast(16))
                .joinToString("\n")
        )
        editor.apply()
    }
}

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
        is String -> if (raw.isNotBlank() &&
            raw.length <= 512
        ) {
            setOf(raw)
        } else {
            preserveCorruptRaw(key, raw)
            emptySet()
        }
        is Set<*> -> raw.map { it.toString() }
            .filter { it.isNotBlank() }.toSet()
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
        is String -> raw.trim().toLongOrNull()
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
        is String -> raw.trim().toIntOrNull()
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
    val recovered = (raw as? String)?.trim()?.lowercase()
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
