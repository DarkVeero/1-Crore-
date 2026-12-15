package com.example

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
    return capErrorDetailText(text, maxChars)
}
