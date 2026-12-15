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
