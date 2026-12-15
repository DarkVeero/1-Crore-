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
// when the raw value cannot be recovered they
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

internal fun SharedPreferences.preserveCorruptRaw(
    key: String,
    raw: Any?
) {
    if (raw == null) return
    runCatching {
        val repr = when (raw) {
            is Set<*> -> raw.map { it.toString() }
                .sorted().joinToString("\n")
            else -> raw.toString()
        }
        if (repr.isBlank()) return@runCatching
        val preservedKey = corruptRawKey(key)
        val existing = safeGetString(preservedKey, null)
        val alreadyPreserved = existing != null &&
            (existing == repr ||
                existing.startsWith(repr + "\n") ||
                existing.endsWith("\n" + repr) ||
                ("\n" + repr + "\n") in existing)
        val merged = when {
            existing.isNullOrBlank() -> repr
            alreadyPreserved -> existing
            else -> existing + "\n" + repr
        }.take(262_144)
        if (merged != existing) {
            edit().putString(preservedKey, merged).apply()
        }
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
    return when (raw) {
        is Number, is Boolean -> raw.toString()
        is Set<*> -> raw.singleOrNull()?.toString()
            ?: run {
                preserveCorruptRaw(key, raw)
                default
            }
        else -> {
            preserveCorruptRaw(key, raw)
            default
        }
    }
}

internal fun SharedPreferences.safeGetLongPreserving(
    key: String,
    default: Long
): Long {
    runCatching { getLong(key, default) }
        .onSuccess { return it }
    val raw = rawPrefValue(key) ?: return default
    val recovered = when (raw) {
        is Number -> raw.toLong()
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
        is Number -> raw.toLong()
            .takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }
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
