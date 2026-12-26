package com.example.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import com.example.announcements.containsUrlBidiControl
import com.example.announcements.hasValidHttpsHostLabels
import com.example.announcements.percentEncodeNonAsciiUrlSuffix
import com.example.data.local.boundedBookVolumeNumber
import com.example.data.local.combinedBookVolumeLabel
import com.example.data.local.clampBookSizeBytes
import com.example.data.local.clampBookSizeMB
import com.example.data.local.normalizeBookVolume
import com.example.qa.BookEntry
import com.example.qa.LibraryFiles
import com.example.qa.BookRepository
import com.example.qa.QaConfig
import com.example.qa.QaConfigStore
import com.example.qa.QaEntry
import com.example.qa.QaRepository
import com.example.qa.QaTopicRow
import com.example.qa.runCatchingCancellable
import com.example.qa.truncateSurrogateSafe
import com.example.preserveCorruptRaw
import com.example.removeCorruptRaw
import com.example.ui.theme.AppThemeColors
import com.example.update.UpdateConfig
import kotlinx.coroutines.launch

// Fix 247 (Ask Any Question, 2 Dec 2026): the question popup.
// Medium on purpose — bigger than the announcement popup so answers stay
// readable, but never full screen. Top line states the honesty rule:
// answers are FOUND by AI in the books, never written by AI.
// Answers show minimum 3 per page when they exist (best match first —
// a Fatwa entry ranks next to a direct answer when its keywords overlap
// the question), with a Next button for more related answers. When the
// question and its answer are both fully clear, the best match stands
// alone at the top and the rest are related extras. No match at all
// shows "Not available yet" in English.
// Fix 251 (2 Dec 2026): the popup opens with a mode chooser — Question
// (answers) or Book (PDFs). Languages are Urdu / English / Arabic
// (Roman Urdu removed); the reference follows the picked language;
// answers carry a title and **bold** main lines; Copy / "Share to your
// bro" are black pill buttons; every search is saved to this phone's
// history (tap re-runs it, × deletes one, Clear all empties it).

// Round 13 Area C (P3-3): Ask/Book query cap.
internal const val MAX_ASK_QUERY_LENGTH = 500

private const val QA_PAGE_SIZE = 3

// Fix 307 (owner 5 Dec 2026): Contact us — the Rza Official WhatsApp
// channel. The number lives in the channel description (owner adds it
// himself); the app carries only this link, never a phone number.
private const val RZA_OFFICIAL_CHANNEL_URL =
    "https://whatsapp.com/channel/0029VbASCFE4tRs0xSB7E61B"

// Fix 251 (2 Dec 2026): answers in 3 languages — Urdu (exact book text),
// English, Arabic. Roman Urdu removed by owner order — a Roman Urdu
// question still works (keywords match), but the answer shows in Urdu
// by default. Arabic quotes inside an answer stay Arabic in every
// language; only the rest is translated.
internal enum class QaAnswerLang(val label: String) {
    URDU("Urdu"),
    ENGLISH("English"),
    ARABIC("Arabic")
}

// Fix 277 (B-NEW-18): the language picker is driven by
// qa_config.languages — an owner editing the list changes what the
// picker shows. Unknown codes are ignored; an empty/unreadable list
// falls back to all three languages, never to an empty picker.
internal fun configuredAnswerLangs(config: QaConfig): List<QaAnswerLang> {
    // Round 42 Area C (F5): aliases canonicalise;
    // an explicitly empty/unrecognised restriction
    // fails closed (empty picker), never all three.
    if (config.languages.isEmpty()) return emptyList()
    return config.languages.mapNotNull { code ->
        when (com.example.qa.canonicalConfigLanguage(code)) {
            "ur" -> QaAnswerLang.URDU
            "en" -> QaAnswerLang.ENGLISH
            "ar" -> QaAnswerLang.ARABIC
            else -> null
        }
    }.distinct()
}

// Round 24 Area C (P3): auto-detect must not bypass the
// configured languages — a detected language the owner
// removed from qa_config.languages (picker hidden) still
// became the answer language on every search. Clamp the
// detection to the configured list, else its first entry
// (the same fallback the config-arrival guard uses).
internal fun clampConfiguredAnswerLang(
    detected: QaAnswerLang,
    config: QaConfig
): QaAnswerLang {
    val configured = configuredAnswerLangs(config)
    return if (detected in configured) detected else configured.firstOrNull() ?: QaAnswerLang.URDU
}

// Fix 293: the topic row's title follows the picked language like
// the card title does; the Urdu title is the fallback, and a blank
// title shows the question.
// Round 26 Area C (P3): that question fallback ignored
// questionEn/questionAr and fell through to the Roman-Urdu
// `question` — English/Arabic rows leaked Roman Urdu even when
// their own language's question was seeded. Same pattern as
// questionText: EN questionEn -> questionUr, AR questionAr ->
// questionUr, UR questionUr; the Roman `question` never shows
// (a row with nothing seeded in any script language is blank).
internal fun topicRowTitle(row: QaTopicRow, answerLang: QaAnswerLang): String {
    val title = when (answerLang) {
        QaAnswerLang.ENGLISH -> row.titleEn.ifBlank { row.title }
        QaAnswerLang.ARABIC -> row.titleAr.ifBlank { row.title }
        QaAnswerLang.URDU -> row.title
    }
    if (title.isNotBlank()) return title
    return when (answerLang) {
        QaAnswerLang.ENGLISH -> row.questionEn.ifBlank { row.questionUr }
        QaAnswerLang.ARABIC -> row.questionAr.ifBlank { row.questionUr }
        QaAnswerLang.URDU -> row.questionUr
    }
}

// Fix 251: the popup opens with a mode chooser — Question (answers) or
// Book (PDFs). The mode decides which cloud collection is searched.
internal enum class AskMode {
    NONE,
    QUESTION,
    BOOK
}

// Fix 251: Ask history — local only (SharedPreferences, never the cloud).
// Every search is saved, newest first, max 20, deduped. Tap re-runs it.
internal data class AskHistoryItem(val mode: AskMode, val query: String)

internal object AskHistoryStore {
    private const val PREFS_NAME = "ask_history_prefs"
    private const val KEY_HISTORY = "history_v2"
    private const val KEY_HISTORY_V1 = "history_v1"
    private const val MAX_HISTORY = 20
    // Round 3 Area C: per-query length cap (a pasted essay was
    // stored whole, 20 times).
    internal const val MAX_QUERY_CHARS = 500

    // Round 3 Area C: escape the record separators. A query
    // containing a newline or \u0001 split into fake history
    // entries (or swallowed the next one) on reload.
    internal fun encodeQuery(query: String): String = query
        .replace("\\", "\\\\")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\u0001", "\\u0001")

    internal fun decodeQuery(raw: String): String {
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            if (raw[i] == '\\' && i + 1 < raw.length) {
                when (raw[i + 1]) {
                    'n' -> { out.append('\n'); i += 2 }
                    'r' -> { out.append('\r'); i += 2 }
                    '\\' -> { out.append('\\'); i += 2 }
                    'u' -> {
                        if (raw.startsWith("\\u0001", i)) {
                            out.append('\u0001'); i += 6
                        } else {
                            out.append(raw[i]); i++
                        }
                    }
                    else -> { out.append(raw[i]); i++ }
                }
            } else {
                out.append(raw[i]); i++
            }
        }
        return out.toString()
    }

    // Round 37 Area C (F11a): a present-but-corrupt
    // (non-String) history slot is preserved aside
    // before the next persist overwrites it — it read
    // as empty and the only copy was destroyed. A
    // blank v2 is absent too (it shadowed a real v1,
    // which the next persist then removed).
    private fun readHistoryRaw(
        prefs: android.content.SharedPreferences,
        key: String
    ): String? {
        val rawValue = runCatching { prefs.all[key] }
            .getOrNull() ?: return null
        val raw = rawValue as? String
        if (raw == null) {
            prefs.preserveCorruptRaw(key, rawValue)
            return null
        }
        return raw.takeIf { it.isNotBlank() }
    }

    fun load(context: Context): List<AskHistoryItem> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // v2 (escaped) wins; v1 (raw) migrates on first persist.
        // Round 32 Area C (P3-5): each read guarded on
        // its own — a corrupt-typed v2 value reads as
        // absent (v1 still migrates) and a corrupt v1
        // as empty, never a ClassCastException.
        val v2 = readHistoryRaw(prefs, KEY_HISTORY)
        if (v2 != null) {
            val v2Items = parseHistoryRaw(v2, escaped = true)
            if (v2Items.isNotEmpty()) return v2Items
            // Round 39 Area C (F5): a non-blank v2 with
            // ZERO valid lines (garbage string) shadowed
            // a real v1 — load returned empty and the
            // next persist removed v1, losing the
            // history whole. Zero-valid v2 falls back
            // to v1 like a blank/corrupt v2, and the
            // garbage is preserved aside before any
            // persist overwrites it.
            // Round 40 Area C (NEW8): preserve the
            // garbage v2 aside even with NO v1 — the
            // next persist overwrote it unpreserved,
            // destroying the only copy. A zero-valid
            // garbage v1 beside it is preserved too,
            // before persist removes it.
            prefs.preserveCorruptRaw(KEY_HISTORY, v2)
            val v1 = readHistoryRaw(prefs, KEY_HISTORY_V1)
            if (v1 != null) {
                val v1Items =
                    parseHistoryRaw(v1, escaped = false)
                if (v1Items.isEmpty()) {
                    prefs.preserveCorruptRaw(
                        KEY_HISTORY_V1, v1
                    )
                }
                return v1Items
            }
            return v2Items
        }
        val raw = readHistoryRaw(prefs, KEY_HISTORY_V1)
            ?: return emptyList()
        val v1Items = parseHistoryRaw(raw, escaped = false)
        // Round 40 Area C (NEW8): garbage v1 alone —
        // persist removed it unpreserved.
        if (v1Items.isEmpty()) {
            prefs.preserveCorruptRaw(KEY_HISTORY_V1, raw)
        }
        return v1Items
    }

    private fun parseHistoryRaw(
        raw: String,
        escaped: Boolean
    ): List<AskHistoryItem> {
        // Round 37 Area C (F11a): bounded read — scan
        // line by line and stop at MAX_HISTORY valid
        // items (and a bounded number of lines / line
        // length) instead of splitting a mega raw
        // whole before take(20). A persisted line is
        // at most ~3k chars (500-char query, escaped);
        // the line cap is generous headroom, and an
        // overlong line still yields its bounded head
        // exactly as the old trim+truncate judged it.
        val items = mutableListOf<AskHistoryItem>()
        // Round 43 Area C: dedupe DURING the scan —
        // the cap counted duplicates, so 20 copies
        // of one query hid every distinct entry
        // behind them (distinctBy after the cap
        // returned 1).
        val seen = mutableSetOf<Pair<AskMode, String>>()
        var start = 0
        var linesScanned = 0
        // Round 42 Area C (F14): garbage head must
        // not hide the valid tail — scan until
        // MAX_HISTORY valid, bounded by total size.
        while (start <= raw.length &&
            start <= 2_000_000 &&
            items.size < MAX_HISTORY &&
            linesScanned < 100_000
        ) {
            val newline = raw.indexOf('\n', start)
            val lineEnd = if (newline < 0) raw.length else newline
            val line = raw.substring(
                start, minOf(lineEnd, start + MAX_LINE_CHARS)
            )
            linesScanned++
            val parts = line.split("\u0001", limit = 2)
            if (parts.size == 2) {
                val mode = when (parts[0]) {
                    "Q" -> AskMode.QUESTION
                    "B" -> AskMode.BOOK
                    else -> null
                }
                if (mode != null) {
                    val query = (if (escaped) {
                        decodeQuery(parts[1])
                    } else {
                        parts[1]
                    }).trim()
                        .truncateSurrogateSafe(MAX_QUERY_CHARS)
                    if (query.isNotEmpty() &&
                        seen.add(mode to query)
                    ) {
                        items.add(AskHistoryItem(mode, query))
                    }
                }
            }
            if (newline < 0) break
            start = newline + 1
        }
        return items
    }

    private const val MAX_LINE_CHARS = 4_096

    private fun persist(context: Context, items: List<AskHistoryItem>) {
        // Round 40 Area C (NEW8): before this persist
        // overwrites v2 / removes v1, any zero-valid
        // garbage still sitting in either slot is
        // preserved aside (load already does this on
        // its paths; this covers a valid v2 beside a
        // garbage v1, which load never inspected).
        // Valid history being replaced by a user
        // delete/clear is NOT preserved.
        val prefs = context.getSharedPreferences(
            PREFS_NAME, Context.MODE_PRIVATE
        )
        readHistoryRaw(prefs, KEY_HISTORY)?.let { existing ->
            if (parseHistoryRaw(existing, escaped = true)
                    .isEmpty()
            ) {
                prefs.preserveCorruptRaw(KEY_HISTORY, existing)
            }
        }
        readHistoryRaw(prefs, KEY_HISTORY_V1)?.let { existing ->
            if (parseHistoryRaw(existing, escaped = false)
                    .isEmpty()
            ) {
                prefs.preserveCorruptRaw(
                    KEY_HISTORY_V1, existing
                )
            }
        }
        val raw = items.take(MAX_HISTORY).joinToString("\n") { item ->
            "${if (item.mode == AskMode.QUESTION) "Q" else "B"}\u0001" +
                encodeQuery(item.query.truncateSurrogateSafe(MAX_QUERY_CHARS))
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_HISTORY, raw).remove(KEY_HISTORY_V1).apply()
    }

    fun save(context: Context, mode: AskMode, query: String): List<AskHistoryItem> {
        val clean = query.trim().truncateSurrogateSafe(MAX_QUERY_CHARS)
        if (clean.isEmpty() || mode == AskMode.NONE) return load(context)
        val items = (listOf(AskHistoryItem(mode, clean)) + load(context))
            .distinctBy { it.mode to it.query }
            .take(MAX_HISTORY)
        persist(context, items)
        return items
    }

    fun delete(context: Context, item: AskHistoryItem): List<AskHistoryItem> {
        val items = load(context).filterNot { it == item }
        persist(context, items)
        return items
    }

    fun clear(context: Context) {
        // An explicit user clear clears the preserved
        // corrupt copies too — history the user wiped
        // must not linger aside in prefs.
        val editor = context.getSharedPreferences(
            PREFS_NAME, Context.MODE_PRIVATE
        ).edit().remove(KEY_HISTORY).remove(KEY_HISTORY_V1)
        editor.removeCorruptRaw(KEY_HISTORY)
        editor.removeCorruptRaw(KEY_HISTORY_V1)
        editor.apply()
    }

    // Fix 277 (B-NEW-24): clear only one mode's history — the "Clear
    // all" button sits under the mode-filtered Recent list, so wiping
    // both modes was a surprise. The other mode's items are kept.
    fun clearMode(context: Context, mode: AskMode): List<AskHistoryItem> {
        val items = load(context).filterNot { it.mode == mode }
        persist(context, items)
        return items
    }
}

// Round 3 Area C: Ask links are https-only. Book/page URLs come
// from the data file; a poisoned or mistyped entry (http,
// javascript:, intent:, file:) must never reach ACTION_VIEW.
// Host must be present and the URL must carry no whitespace or
// control characters.
internal fun isAllowedAskLink(url: String): Boolean {
    val clean = url.trim()
    // Round 36 Area C (C5): the same 2048 cap the
    // announcement/QaConfig URLs carry — a data-file
    // URL of any length reached ACTION_VIEW whole.
    // Rejected, never truncated (a cut URL is wrong).
    if (clean.isEmpty() || clean.length > 2_048 ||
        clean.any { it.isWhitespace() || it.isISOControl() }
    ) {
        return false
    }
    // Round 41 Area C (NEW5): bidi controls spoof
    // the displayed destination, like the
    // announcement validator (containsUrlBidiControl).
    if (containsUrlBidiControl(clean)) return false
    // Round 4 Area C (P3): strict host parse. The old substring
    // host check passed userinfo spoofs
    // (https://dawateislami.net@evil.example), bad ports,
    // underscore/percent/backslash hosts and empty labels
    // ("a..b", ".com", "-bad-.com"). Parse with java.net.URI and
    // validate every label; no userinfo, no backslash anywhere
    // (browsers treat it as a path separator).
    if ('\\' in clean) return false
    // Round 42 Area C (F25): nested scheme in the
    // authority is a spoof, never a host.
    val authority = clean.substringAfter("://", "")
        .substringBefore('/').substringBefore('?')
        .substringBefore('#')
    if (authority.contains("://") ||
        authority.equals("https", true) ||
        authority.equals("http", true)
    ) return false
    // Round 40 Area C (NEW9): judge the encoded
    // form, like the announcement validator — a
    // non-ASCII path/query/fragment IRI is a real
    // link, a non-ASCII host still fails.
    val encoded = percentEncodeNonAsciiUrlSuffix(clean)
        ?: return false
    val uri = try {
        java.net.URI(encoded)
    } catch (_: Exception) {
        return false
    }
    if (!uri.scheme.equals("https", ignoreCase = true)) return false
    if (uri.userInfo != null) return false
    if (uri.port != -1 && uri.port !in 1..65535) return false
    // Round 33 Area C (P4-5): the label rule itself is
    // the shared hasValidHttpsHostLabels (announcement
    // URLs now judge by the same rule) — behaviour
    // here is unchanged.
    return hasValidHttpsHostLabels(uri.host)
}

// Round 10 Area C (P3-5): the Source line, or null when the
// hawala is blank. Entries with no hawala (37 of the 136 Durood
// posters) printed a bare "Source: " in share text, Durood copy
// text and the Durood dialog — the answer card already hid it.
// Never invent a hawala; omit the line.
internal fun sourceLineOrNull(reference: String): String? =
    reference.trim().takeIf { it.isNotBlank() }?.let { "Source: $it" }

// Round 32 Area C (P4-4): the Durood dialog's body. A
// fazilat-only entry (58 of 136, no Arabic text on the
// poster) carries its fazilat/riwayat in the answer —
// that is what the user tapped the Durood name for, so
// it shows (bold markers stripped, like copy text)
// instead of an empty body / "not added yet" toast.
// An entry WITH Arabic text keeps showing exactly that
// text, airaab and all, as before.
internal fun duroodDialogBodyText(entry: QaEntry): String =
    entry.duroodTextAr.ifBlank { stripBoldMarkers(entry.answer) }

// Fix 251: **bold** markers in an answer render bold; share/copy text
// strips the markers so the sent text stays plain.
// Fix 277 (B-NEW-21): only MATCHED pairs bold — an odd segment is
// bold only when a closing "**" follows it. Before, one stray "**"
// bolded everything after it to the end of the card.
private fun parseBold(text: String): AnnotatedString {
    val parts = text.split("**")
    return buildAnnotatedString {
        parts.forEachIndexed { index, part ->
            if (index % 2 == 1 && index < parts.size - 1) {
                pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
                append(part)
                pop()
            } else {
                append(part)
            }
        }
    }
}

private fun stripBoldMarkers(text: String): String = text.replace("**", "")

// Fix 289 (Read more / Read less, owner 3 Dec 23:41 PKT): long answers
// show a preview first — the user taps to read the rest, so a long
// answer never pushes the other cards off the screen. The preview is
// ~350 visible characters: at this card's width that is a long teaser
// (a 4-line cut would be ~120 chars and would collapse nearly every
// answer, including the short Durood ones) — 350 keeps medium answers
// whole and collapses only genuinely long ones (e.g. the Madani
// Muzakra answers). The cut lands on a word boundary and an unclosed
// "**" is closed, so parseBold keeps working on the preview.
private const val ANSWER_PREVIEW_LIMIT = 350

internal fun previewText(answer: String): String {
    if (stripBoldMarkers(answer).length <= ANSWER_PREVIEW_LIMIT) return answer
    var cut = ANSWER_PREVIEW_LIMIT.coerceAtMost(answer.length)
    val floor = (cut - 40).coerceAtLeast(0)
    while (cut > floor && !answer[cut - 1].isWhitespace()) cut--
    if (cut <= 0) cut = ANSWER_PREVIEW_LIMIT.coerceAtMost(answer.length)
    // Round 15 Area C (P3-1): surrogate-safe cut — when no
    // word boundary sits inside the search window the cut
    // lands on the floor and could split an emoji pair,
    // leaving a lone high surrogate in the preview.
    var preview = answer.truncateSurrogateSafe(cut).trimEnd()
    // Odd count of "**" markers means a bold span was cut open — close it.
    if (preview.split("**").size % 2 == 0) preview += "**"
    return preview
}

// Signal words for auto-detecting the question's language. Neutral
// loanwords (durood, namaz, salah, wuzu, roza) are in neither set —
// they appear in both English and Roman Urdu questions. Fix 251: any
// Latin-script question with an English signal word gets English;
// every other Latin-script question (including Roman Urdu) gets Urdu.
// Fix 298: Urdu and Arabic share the Arabic-script block, so the
// auto-detect tells them apart by their own letters. Urdu-only:
// ے ھ ٹ ڈ ڑ ں ہ ی ک گ چ پ. Arabic-only: آ أ إ ة ى ء ؤ ئ ك ي.
// (U+0647 ہ is typed in both, so it belongs to neither set.)
private val URDU_SCRIPT_LETTERS = setOf(
    '\u06D2', '\u06BE', '\u0679', '\u0688', '\u0691', '\u06BA',
    '\u06C1', '\u06CC', '\u06A9', '\u06AF', '\u0686', '\u067E'
)
private val ARABIC_SCRIPT_LETTERS = setOf(
    '\u0622', '\u0623', '\u0625', '\u0629', '\u0649', '\u0621',
    '\u0624', '\u0626', '\u0643', '\u064A'
)

private val ENGLISH_SIGNAL_WORDS = setOf(
    // Fix 276 (B-NEW-6): "is" and "the" were in this set — Roman Urdu
    // "is" (= "this", e.g. "is durood ka sawab kya hai") counted as an
    // English hit, so a Roman Urdu question got an English answer.
    // Remaining words do not occur in Roman Urdu questions.
    "what", "how", "why", "when", "where", "reward", "benefit",
    "pray", "read", "recite", "prophet", "should", "can", "does", "please",
    "tell", "about", "meaning", "virtue", "blessing", "fasting", "ablution"
)

@Composable
fun AskQuestionDialog(
    qaRepository: QaRepository,
    bookRepository: BookRepository,
    isOnline: Boolean,
    onDismiss: () -> Unit
) {
    val palette = AppThemeColors.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // Fix 253: backend config (qa_config) — empty-state text + share label.
    // Loaded once when the popup opens; built-in defaults apply until then.
    var qaConfig by remember { mutableStateOf(QaConfig()) }
    LaunchedEffect(Unit) {
        qaConfig = QaConfigStore.fetch(context)
    }
    // Fix 319 (owner 8 Dec 2026 — "app band he na karna parry"):
    // Ask never triggered a sync — only app start + Home open did —
    // so a user sitting in Ask watched "Downloading, please wait."
    // while nothing retried until the next app open. Start a pass
    // when the popup opens; refresh() is a no-op while a sync is
    // already in flight, so this is safe on every open.
    LaunchedEffect(Unit) {
        com.example.qa.LocalDataSync.refresh(context)
        // Files system (25 Dec 2026): popup khultay hi files list
        // server se refresh — nayi file bina app update dikhegi.
        LibraryFiles.refreshList(context)
    }

    var queryText by remember { mutableStateOf("") }
    // Fix 312: the last question actually searched (queryText can hold
    // an older string after a history tap — runSearch takes the
    // override). openTopic filters the topic list to this question.
    var lastSearchQuestion by remember { mutableStateOf("") }
    var isSearching by remember { mutableStateOf(false) }
    // Fix 288 (search speed): every search gets a fresh token; the
    // background rerank applies only while its token is still the
    // latest — a rerank that lands after the user searched something
    // else must never overwrite the newer results.
    var searchToken by remember { mutableIntStateOf(0) }
    var searched by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<QaEntry>>(emptyList()) }
    // Fix 249: book results. When the user asks for a book (or a plain
    // name finds no answer), the popup shows book cards instead of
    // answers — title first, then the English year, then the size.
    var bookResults by remember { mutableStateOf<List<BookEntry>>(emptyList()) }
    var showBooks by remember { mutableStateOf(false) }
    // Fix 252: book language filter — which language's books to show.
    // Defaults to Urdu; "all" shows every language.
    var bookLangFilter by remember { mutableStateOf("ur") }
    // Fix 270: the Durood dialog — the linked Durood entry, opened by
    // the answer card's "View Durood-e-Taj" button. Null = closed.
    var duroodDialogEntry by remember { mutableStateOf<QaEntry?>(null) }
    var duroodLoading by remember { mutableStateOf(false) }
    // Fix 293 (owner 4 Dec 2026): "More on this topic" — the topic
    // button under an answer card swaps the results area for every
    // question of that entry's book. topicBookName = the book being
    // browsed (null = normal search results); topicHeading = its
    // display name; topicEntry = the full entry opened from a topic
    // row (null = the question list). The search results underneath
    // are untouched, so Back returns to them exactly as they were.
    var topicBookName by remember { mutableStateOf<String?>(null) }
    var topicHeading by remember { mutableStateOf("") }
    var topicRows by remember { mutableStateOf<List<QaTopicRow>>(emptyList()) }
    var topicLoading by remember { mutableStateOf(false) }
    var topicEntry by remember { mutableStateOf<QaEntry?>(null) }
    // Round 6 Area C (P3): a topic-row tap loads the full entry —
    // it has its own loading flag now (see openTopicEntry).
    var topicEntryLoading by remember { mutableStateOf(false) }
    // Fix 294 (owner 4 Dec 2026): "More on this topic" for BOOKS —
    // the topic button under a book card swaps the results area for
    // every book on that book's topic (all Seerat books for a Seerat
    // book). Same shape as the Fix 293 Q&A topic view: the search
    // results underneath are untouched, so Back returns to them
    // exactly as they were.
    var bookTopicQuery by remember { mutableStateOf<String?>(null) }
    var bookTopicHeading by remember { mutableStateOf("") }
    var bookTopicResults by remember { mutableStateOf<List<BookEntry>>(emptyList()) }
    var bookTopicLoading by remember { mutableStateOf(false) }
    var page by remember { mutableIntStateOf(0) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    // Fix 303 (owner spec 15:06): while File B is still downloading,
    // every search shows this line ("Downloading, please wait.") above
    // the results — it never hides them, and it never replaces the
    // "Not available yet" state (that state only shows once the
    // download is complete). Set fresh on every search.
    var downloadingNotice by remember { mutableStateOf<String?>(null) }
    // Fix 248: the language the answers show in. Defaults to Urdu (exact
    // book text); the question's language picks it automatically below.
    var answerLang by remember { mutableStateOf(QaAnswerLang.URDU) }
    // Fix 276 (B-NEW-7): once the user taps the language picker, their
    // choice sticks for the whole popup — runSearch must not auto-detect
    // over it on every new search.
    var langPickedManually by remember { mutableStateOf(false) }
    // Fix 289 (Read more / Read less): which answer cards are expanded
    // — keyed by entry id, so expanding one card never expands another.
    // A new search clears it (stale ids must not re-expand new results).
    var expandedAnswers by remember { mutableStateOf<Set<String>>(emptySet()) }
    // Fix 281 (B-NEW-18 follow-up): the config-language guard lives
    // here, not in LaunchedEffect(Unit) above — answerLang is declared
    // below that block, so the guard there did not compile
    // ("Unresolved reference 'answerLang'"). Runs when the fetched
    // config arrives; if it excludes the current pick (e.g. Urdu
    // removed by the owner), fall back to the first configured language.
    LaunchedEffect(qaConfig) {
        answerLang = clampConfiguredAnswerLang(answerLang, qaConfig)
    }
    // Fix 251: which half of the popup is open — nothing until the user
    // picks Question or Book on the chooser.
    var askMode by remember { mutableStateOf(AskMode.NONE) }
    // Fix 307 (owner 5 Dec 2026): Contact us sheet (false = closed).
    // Fix 308 (owner 6 Dec 2026, FINAL — half-and-half, voice note
    // 02:17 PKT): on EACH of the two header lines only the FIRST half
    // animates and the second half stays static, on the same visual
    // line: "Found by AI" animates + ", not generated by AI." is
    // static, and "Want to add your notes," animates + "book or
    // question?" is static. Each animated span enters slower (~600ms
    // fade + slide, once per open) AND keeps a STRONG pulse loop
    // afterwards (alpha 1 -> 0.35 plus a +/-2dp horizontal slide,
    // ~900ms) so it is unmistakably animated whenever he looks —
    // Fix 309 (owner phone test 6 Dec 06:10 PKT: the old gentle
    // 1 -> 0.55 alpha-only pulse was invisible to him). The loop
    // lives on the AnimatedVisibility's OWN modifier (see the header
    // below) — an outer graphicsLayer node, independent of the
    // entrance fade — so the entrance can never swallow it.
    // Reduce motion = instant entrance and no loop (the pulse targets
    // stay 1f / 0f, so nothing moves).
    var showContactSheet by remember { mutableStateOf(false) }
    val reduceMotion = rememberReduceMotion()
    val headerAnimMs = if (reduceMotion) 0 else 600
    var headerVisible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { headerVisible = true }
    val headerPulse = rememberInfiniteTransition(label = "header_pulse")
    val headerSlidePx = with(LocalDensity.current) { 2.dp.toPx() }
    val aiNoteAlpha by headerPulse.animateFloat(
        initialValue = 1f,
        targetValue = if (reduceMotion) 1f else 0.35f,
        animationSpec = infiniteRepeatable(
            animation = tween(900, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "ai_note_alpha"
    )
    val aiNoteSlide by headerPulse.animateFloat(
        initialValue = if (reduceMotion) 0f else -headerSlidePx,
        targetValue = if (reduceMotion) 0f else headerSlidePx,
        animationSpec = infiniteRepeatable(
            animation = tween(900, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "ai_note_slide"
    )
    val contactPromptAlpha by headerPulse.animateFloat(
        initialValue = 1f,
        targetValue = if (reduceMotion) 1f else 0.35f,
        animationSpec = infiniteRepeatable(
            animation = tween(900, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "contact_prompt_alpha"
    )
    val contactPromptSlide by headerPulse.animateFloat(
        initialValue = if (reduceMotion) 0f else -headerSlidePx,
        targetValue = if (reduceMotion) 0f else headerSlidePx,
        animationSpec = infiniteRepeatable(
            animation = tween(900, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "contact_prompt_slide"
    )
    // Fix 251: this phone's Ask history, loaded once.
    var history by remember { mutableStateOf(AskHistoryStore.load(context)) }

    val totalPages = if (results.isEmpty()) 0 else (results.size + QA_PAGE_SIZE - 1) / QA_PAGE_SIZE
    val pageEntries = results.drop(page * QA_PAGE_SIZE).take(QA_PAGE_SIZE)
    // Fix 249: same paging for book results.
    // Fix 252: filtered by the language chips above (Urdu by default).
    // Round 1 Area C: the default Urdu filter must not hide a book
    // that exists only in another language (Arabic/English/Pashto) —
    // that showed "Not available yet" for a book the search HAD
    // found. When the picked language has nothing but other
    // languages do, show those (with the notice below) instead.
    val langFilteredBookResults = if (bookLangFilter == "all") bookResults else bookResults.filter { it.language == bookLangFilter }
    val bookLangFallback = langFilteredBookResults.isEmpty() && bookResults.isNotEmpty()
    val filteredBookResults = if (bookLangFallback) bookResults else langFilteredBookResults
    val bookTotalPages = if (filteredBookResults.isEmpty()) 0 else (filteredBookResults.size + QA_PAGE_SIZE - 1) / QA_PAGE_SIZE
    val bookPageEntries = filteredBookResults.drop(page * QA_PAGE_SIZE).take(QA_PAGE_SIZE)

    // Fix 251: the answer as shown — in the picked language. An entry
    // without that language's text yet falls back to the exact Urdu answer,
    // never to an empty card.
    fun answerText(entry: QaEntry): String = when (answerLang) {
        QaAnswerLang.ENGLISH -> entry.answerEn.ifBlank { entry.answer }
        QaAnswerLang.ARABIC -> entry.answerAr.ifBlank { entry.answer }
        QaAnswerLang.URDU -> entry.answer
    }

    // Fix 251: the reference (hawala) follows the picked language too —
    // never Roman. Falls back to the Urdu reference when the picked
    // language's reference is not seeded yet.
    fun referenceText(entry: QaEntry): String = when (answerLang) {
        QaAnswerLang.ENGLISH -> entry.referenceEn.ifBlank { entry.reference }
        QaAnswerLang.ARABIC -> entry.referenceAr.ifBlank { entry.reference }
        QaAnswerLang.URDU -> entry.reference
    }

    // Fix 251: the question as shown, in the picked language when seeded.
    // Fix 267: Urdu mode uses the Urdu-script question (questionUr) so the
    // share's Q line is Urdu script too — never Roman in Urdu mode.
    // Fix 277 (B-NEW-5): the fallback is NEVER the Roman-Urdu `question`
    // in any mode — an unseeded per-language question falls back to the
    // Urdu-script question, and when even that is unseeded the Q line is
    // blank (the card hides it, the share omits it) instead of showing
    // Roman Urdu in Urdu/English/Arabic mode.
    fun questionText(entry: QaEntry): String = when (answerLang) {
        QaAnswerLang.ENGLISH -> entry.questionEn.ifBlank { entry.questionUr }
        QaAnswerLang.ARABIC -> entry.questionAr.ifBlank { entry.questionUr }
        QaAnswerLang.URDU -> entry.questionUr
    }

    // Fix 262 (owner 3 Dec 07:51 PKT): the card title (topic) follows the
    // picked language too — English title in English, Arabic title in
    // Arabic, Urdu title in Urdu. Falls back to the Urdu title when the
    // picked language's title is not seeded yet.
    fun titleText(entry: QaEntry): String = when (answerLang) {
        QaAnswerLang.ENGLISH -> entry.titleEn.ifBlank { entry.title }
        QaAnswerLang.ARABIC -> entry.titleAr.ifBlank { entry.title }
        QaAnswerLang.URDU -> entry.title
    }

    // Fix 251: pick the answer language from the question itself. No Latin
    // letters at all means Urdu script — Urdu answer. Latin script with an
    // English signal word means English; any other Latin-script question
    // (including Roman Urdu) means Urdu, the default. One tap on the
    // picker overrides this for the whole popup.
    fun detectLang(question: String): QaAnswerLang {
        // Fix 298: an Arabic-script question gets the Arabic answer
        // when one is seeded — previously every non-Latin question
        // fell back to Urdu, so Arabic questions never auto-detected
        // Arabic. Urdu-specific letters are checked first (a question
        // carrying any of them is Urdu); Arabic-specific letters mean
        // Arabic; shared-letters-only text stays Urdu, the default.
        if (question.any { it in URDU_SCRIPT_LETTERS }) return QaAnswerLang.URDU
        if (question.any { it in ARABIC_SCRIPT_LETTERS }) return QaAnswerLang.ARABIC
        if (question.none { it in 'A'..'Z' || it in 'a'..'z' }) return QaAnswerLang.URDU
        val tokens = question.lowercase().split(Regex("[^a-z]+")).filter { it.length >= 2 }
        val englishHits = tokens.count { it in ENGLISH_SIGNAL_WORDS }
        return if (englishHits > 0) QaAnswerLang.ENGLISH else QaAnswerLang.URDU
    }

    fun formatAnswerText(entry: QaEntry): String {
        // Fix 251: the shared text is the question + answer + reference,
        // all in the picked language (bold markers stripped), plus a small
        // app link below it — the DRIVE link, never GitHub.
        // Fix 277 (B-NEW-5): the Q line is omitted entirely when the
        // question is unseeded in every language — never Roman Urdu.
        val q = questionText(entry)
        val qLine = if (q.isBlank()) "" else "Q: $q\n\n"
        // Round 10 Area C (P3-5): no Source line on a blank hawala.
        val sourceLine = sourceLineOrNull(referenceText(entry))
            ?.let { "\n\n$it" }.orEmpty()
        return "${qLine}${stripBoldMarkers(answerText(entry))}$sourceLine\n\nGet the 1 Crore app: ${UpdateConfig.SHARE_APP_DOWNLOAD_URL}"
    }

    // Fix 290 (owner 3 Dec 23:45 PKT): Copy takes ONLY the question +
    // the full answer — no Source line, no app link (those stay on
    // Share). The question is exactly what the card shows ("Q: ..." in
    // the picked language, omitted when unseeded — never Roman Urdu),
    // then a blank line, then the FULL answer with ** markers stripped.
    // It reads answerText(entry), never the Read More preview, so a
    // collapsed card still copies the whole answer.
    fun formatCopyText(entry: QaEntry): String {
        val q = questionText(entry)
        val qLine = if (q.isBlank()) "" else "Q: $q\n\n"
        return "$qLine${stripBoldMarkers(answerText(entry))}"
    }

    // Round 18 Area C (P3-8): honest copy result — a null
    // clipboard (or a throwing setPrimaryClip) used to
    // still toast "Copied".
    fun copyToClipboard(label: String, text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val copied = clipboard != null && runCatching {
            clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
            true
        }.getOrDefault(false)
        Toast.makeText(
            context,
            if (copied) "Copied" else "Could not copy. Please try again.",
            Toast.LENGTH_SHORT
        ).show()
    }

    fun copyAnswer(entry: QaEntry) {
        copyToClipboard("Answer", formatCopyText(entry))
    }

    // Fix 270: copies the Durood's Arabic text + its source, for the
    // Durood dialog's Copy button.
    fun copyDuroodText(entry: QaEntry) {
        // Round 10 Area C (P3-5): no Source line on a blank hawala.
        val sourceLine = sourceLineOrNull(entry.reference)
            ?.let { "\n\n$it" }.orEmpty()
        // Round 18 Area C (P3-8): honest result (see above).
        copyToClipboard(
            "Durood", "${duroodDialogBodyText(entry)}$sourceLine"
        )
    }

    fun shareAnswer(entry: QaEntry) {
        // Fix 303 (offline rule, owner 15:10): Share needs the
        // internet (WhatsApp + the Drive app link in the message) —
        // offline it says so instead of opening a chooser that goes
        // nowhere. Copy stays offline (local text).
        if (!isOnline) {
            Toast.makeText(context, "Internet is not available", Toast.LENGTH_SHORT).show()
            return
        }
        val message = formatAnswerText(entry)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, message)
        }
        val whatsappInstalled = runCatching {
            context.packageManager.getPackageInfo("com.whatsapp", 0)
            true
        }.getOrDefault(false)
        if (whatsappInstalled) {
            val waIntent = Intent(sendIntent).apply { `package` = "com.whatsapp" }
            val launched = runCatching {
                context.startActivity(waIntent)
                true
            }.getOrDefault(false)
            if (launched) return
        }
        // Round 18 Area C (P3-8): a failed chooser launch
        // was swallowed — the tap did nothing, silently.
        val launched = runCatching {
            context.startActivity(Intent.createChooser(sendIntent, "Share answer"))
            true
        }.getOrDefault(false)
        if (!launched) {
            Toast.makeText(
                context,
                "Could not share. Please try again.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    // Fix 249: open a link in the browser. Fix 252: Download only — the
    // link goes straight to the file. No in-app PDF viewer — the app
    // stays light and the host handles preview + download.
    // Fix 277 (B-NEW-24): a failed open is no longer silent — the user
    // gets a toast instead of a dead tap on a bad link.
    fun openLink(url: String) {
        // Fix 303 (offline rule, owner 15:10): every internet link —
        // book download, Read More page, Drive file — checks first.
        // Offline it says so instead of opening a browser that goes
        // nowhere. (Copy, local search and Topic stay offline.)
        if (!isOnline) {
            Toast.makeText(context, "Internet is not available", Toast.LENGTH_SHORT).show()
            return
        }
        // Round 3 Area C: https allowlist (see isAllowedAskLink).
        if (!isAllowedAskLink(url)) {
            Toast.makeText(context, "Could not open this link", Toast.LENGTH_SHORT).show()
            return
        }
        val opened = runCatching {
            context.startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    android.net.Uri.parse(
                        percentEncodeNonAsciiUrlSuffix(url)
                            ?: url.trim()
                    )
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
            true
        }.getOrDefault(false)
        if (!opened) {
            Toast.makeText(context, "Could not open this link", Toast.LENGTH_SHORT).show()
        }
    }

    // Fix 270: the answer card's "View Durood-e-Taj" button — loads the
    // linked Durood entry (its own Arabic text) and opens the Durood
    // dialog. Nothing opens when the entry has no text at all: the
    // button only exists when the link was seeded, and the fetch
    // guards it anyway. Round 32 Area C (P4-4): a fazilat-only
    // entry opens on its fazilat text (duroodDialogBodyText).
    // Fix 277 (B-NEW-14): a linked-but-missing entry no longer dies
    // silently — the user is told the Durood text is not added yet.
    fun openDurood(entry: QaEntry) {
        if (entry.linkedDuroodId.isBlank() || duroodLoading) return
        duroodLoading = true
        // Round 5 Area C (P2): capture the search token — a search /
        // topic tap while this loads supersedes it, and the stale
        // completion must not pop the dialog over the new results
        // (or clear a newer load's flag in finally; the superseding
        // tap resets duroodLoading itself).
        val token = searchToken
        scope.launch {
            try {
                val linked = qaRepository.getById(entry.linkedDuroodId)
                if (token == searchToken) {
                    if (linked != null &&
                        duroodDialogBodyText(linked).isNotBlank()
                    ) {
                        duroodDialogEntry = linked
                    } else {
                        Toast.makeText(context, "Durood text not added yet", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                // Round 17 Area C (P3): try/finally with no catch
                // crashed the dialog on a read failure.
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (token == searchToken) {
                    Toast.makeText(context, "Could not open this Durood", Toast.LENGTH_SHORT).show()
                }
            } finally {
                if (token == searchToken) duroodLoading = false
            }
        }
    }

    // Fix 293 (owner 4 Dec 2026): "More on this topic" — the button
    // under an answer card. The topic is the entry's own book: the
    // results area is replaced by every question of that book, the
    // search underneath untouched. The heading is the book's display
    // name from the entry's own reference (the part before the first
    // comma — Urdu "،" in Urdu/Arabic mode, "," in English), falling
    // back to bookName when the reference carries no name.
    fun topicHeadingFor(entry: QaEntry): String {
        val ref = referenceText(entry)
        val sep = if (answerLang == QaAnswerLang.ENGLISH) "," else "،"
        return ref.substringBefore(sep).trim().ifBlank { entry.bookName }
    }

    // Round 7 Area C (P3): leaving a topic view supersedes ALL
    // in-flight Ask work — bump the shared token AND reset every
    // loading flag. The QA topic Back reset only topicEntryLoading
    // (a topic load still in flight left topicLoading stuck true,
    // and openTopic's early return made the topic button dead for
    // the rest of the popup; a Durood load from the topic entry
    // stuck duroodLoading the same way), and the book topic Back
    // bumped nothing at all — its in-flight load landed after
    // Back, and once a newer search bumped the token its
    // token-guarded finally never cleared bookTopicLoading, so
    // book topics were dead too. Same reset the Change button
    // already did (Round 6).
    fun supersedeInFlightAskWork() {
        searchToken += 1
        isSearching = false
        topicLoading = false
        topicEntryLoading = false
        bookTopicLoading = false
        duroodLoading = false
    }

    fun openTopic(entry: QaEntry) {
        if (entry.bookName.isBlank() || topicLoading) return
        topicBookName = entry.bookName
        topicHeading = topicHeadingFor(entry)
        topicRows = emptyList()
        topicEntry = null
        topicLoading = true
        // Round 5 Area C (P2): a topic tap supersedes any in-flight
        // search/rerank/book-topic/durood load — bump the shared
        // token so their late state writes (finally included) land
        // nowhere, and reset their loading flags here so none sticks
        // (their guarded finally will not clear them).
        searchToken += 1
        val token = searchToken
        isSearching = false
        bookTopicLoading = false
        duroodLoading = false
        topicEntryLoading = false
        scope.launch {
            try {
                // Fix 312: the topic list is filtered to the searched
                // question — an off-topic question of the same book
                // (the rivers Q for a namaz search) must not surface.
                val rows = qaRepository.getQuestionsByBook(
                    entry.bookName, lastSearchQuestion, entry.id
                )
                if (token == searchToken) topicRows = rows
            } catch (e: Exception) {
                // Round 17 Area C (P3): see openDurood.
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (token == searchToken) {
                    topicRows = emptyList()
                    Toast.makeText(context, "Could not open this topic", Toast.LENGTH_SHORT).show()
                }
            } finally {
                if (token == searchToken) topicLoading = false
            }
        }
    }

    // Fix 293: a topic row opens the full entry — the same answer card
    // the search shows (Copy / Share / Download Book / topic button /
    // page link all work there). A missing entry is a toast, never a
    // crash — the row stays in the list.
    fun openTopicEntry(row: QaTopicRow) {
        // Round 6 Area C (P3): bump the shared token and own a
        // loading flag. The old code only CAPTURED the token, so
        // two rapid row taps both landed — the slower first tap
        // overwrote the second tap's entry — and nothing showed
        // the load was running, so the list looked dead. Latest
        // tap wins now; superseding taps reset the flag (the
        // token-guarded finally here will not).
        searchToken += 1
        val token = searchToken
        topicEntryLoading = true
        isSearching = false
        bookTopicLoading = false
        duroodLoading = false
        scope.launch {
            try {
                val full = qaRepository.getEntryById(row.id)
                if (token != searchToken) return@launch
                if (full != null) {
                    topicEntry = full
                } else {
                    Toast.makeText(context, "Could not open this question", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                // Cancellation is never a "could not open" toast.
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (token == searchToken) {
                    Toast.makeText(context, "Could not open this question", Toast.LENGTH_SHORT).show()
                }
            } finally {
                if (token == searchToken) topicEntryLoading = false
            }
        }
    }

    // Fix 294: the topic button under a book card. The topic query
    // comes from the book itself (BookRepository.topicQueryFor — its
    // stored `topic` field once the backfill lands, else its first two
    // title words). Keyword results show at once; the topic rerank
    // runs after in the background and applies only while this topic
    // is still the latest one (a new search or another topic tap drops
    // a stale rerank — same token guard as runSearch). The search
    // results underneath are untouched, so Back returns to them.
    // page is reset to 0: the topic view has no paging (all books, up
    // to 30, in one scroll), and the search results underneath reopen
    // on their first page.
    fun openBookTopic(entry: BookEntry) {
        if (bookTopicLoading) return
        val query = bookRepository.topicQueryFor(entry)
        if (query.isBlank()) return
        bookTopicQuery = query
        bookTopicHeading = entry.topic.ifBlank { query }
        bookTopicResults = emptyList()
        page = 0
        bookTopicLoading = true
        searchToken += 1
        val token = searchToken
        // Round 5 Area C (P2): superseding tap resets the flags of
        // the work it supersedes (their finally is token-guarded).
        isSearching = false
        topicLoading = false
        duroodLoading = false
        topicEntryLoading = false
        scope.launch {
            try {
                // Fix 303 (offline rule, owner 15:10): Topic is a Room
                // query and works offline; the topic rerank below is
                // skipped offline (the keyword order shows directly).
                val outcome = bookRepository.getBooksByTopic(query, isOnline = isOnline)
                // Round 5 Area C (P2): EVERY state write is token-
                // guarded, not just the rerank — the primary write
                // and the finally flag used to land even after a
                // newer search/topic superseded this one, clobbering
                // its results and clearing its loading flag.
                if (token != searchToken) return@launch
                bookTopicResults = outcome.entries
                bookTopicLoading = false
                if (isOnline && outcome.rerankable && outcome.entries.size >= 2) {
                    // Round 12 Area C (P3-1): runCatchingCancellable —
                    // plain runCatching swallowed cancellation and
                    // the dead scope kept writing state / logging
                    // the question as unanswered.
                    val reranked = runCatchingCancellable {
                        bookRepository.rerankTopicBooks(query, outcome.entries)
                    }.getOrNull()
                    if (reranked != null && token == searchToken && bookTopicQuery == query) {
                        bookTopicResults = reranked
                    }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (token == searchToken) bookTopicResults = emptyList()
            } finally {
                if (token == searchToken) bookTopicLoading = false
            }
        }
    }

    // Fix 251: search in the picked mode only — Question searches answers,
    // Book searches PDFs. The old auto-routing (book words in the question)
    // is gone; the mode chooser decides. Every search is saved to the
    // phone's history.
    fun runSearch(queryOverride: String? = null) {
        // Round 13 Area C (P3-3): the query is bounded — a
        // pasted mega-text was tokenized, sent to Gemini and
        // saved to history whole.
        val question = (queryOverride ?: queryText).trim()
            .truncateSurrogateSafe(MAX_ASK_QUERY_LENGTH)
        if (question.isEmpty() || isSearching) return
        // Fix 312: remember the searched question for the topic filter.
        lastSearchQuestion = question
        // Fix 303 (local search): the keyword search runs on the phone
        // now, so offline searching works — the internet gate is gone.
        // When the data file has not downloaded yet, the outcome below
        // says dataNotReady and the message names the real blocker
        // (downloading vs no internet). Gemini rerank / Stage 2 still
        // need internet and fail soft on their own (isAvailable).
        errorMessage = null
        downloadingNotice = null
        // Fix 289: a new search starts with every card collapsed.
        expandedAnswers = emptySet()
        // Fix 293: a new search leaves the topic view too — the topic
        // belonged to the old results.
        topicBookName = null
        topicHeading = ""
        topicRows = emptyList()
        topicEntry = null
        // Fix 294: a new search leaves the book topic view too.
        bookTopicQuery = null
        bookTopicHeading = ""
        bookTopicResults = emptyList()
        // Round 5 Area C (P2): reset the superseded loads' flags —
        // their finally blocks are token-guarded and will not.
        topicLoading = false
        bookTopicLoading = false
        duroodLoading = false
        topicEntryLoading = false
        isSearching = true
        // Round 24 Area C (P3): clamped to qa_config.languages
        // — detection alone bypassed the owner's list.
        if (askMode == AskMode.QUESTION && !langPickedManually) {
            answerLang = clampConfiguredAnswerLang(detectLang(question), qaConfig)
        }
        // Fix 288: the token for this search — the background rerank
        // below applies only while it is still current.
        searchToken += 1
        val token = searchToken
        scope.launch {
            try {
                if (askMode == AskMode.BOOK) {
                    // Fix 288: keyword results show at once — the
                    // Gemini rerank no longer blocks the list. It runs
                    // after and re-sorts only while this search is
                    // still the latest one (and the user is still on
                    // the first page, so nothing jumps under them).
                    // A rerank failure can never clobber the shown
                    // list — it is swallowed here (rerankBooks already
                    // keeps keyword order on any Gemini failure).
                    val books = bookRepository.searchKeyword(question, isOnline = isOnline)
                    // Round 5 Area C (P2): token-guard EVERY state
                    // write below, not just the rerank. A topic tap
                    // (or a newer search after this one's spinner
                    // cleared) supersedes this coroutine; its late
                    // primary write / notice / history / finally flag
                    // used to clobber the newer state — the finally
                    // clearing isSearching mid-newer-search even let
                    // a third search race both.
                    if (token != searchToken) return@launch
                    bookResults = books.entries
                    results = emptyList()
                    showBooks = true
                    page = 0
                    searched = true
                    // Round 13 (R12-B-P2-3 twin): a stored-read failure
                    // must not be logged as unanswered — the book may
                    // be in the index, the read just failed.
                    // Fix 298: mirror the QUESTION branch — a genuine
                    // outage shows "Could not search right now", not
                    // "Not available yet / We will add this book soon".
                    // Fix 303 (owner spec 15:06): while File B is
                    // still downloading, the search shows the
                    // downloading line (proper English) above the
                    // results — never "Not available yet", and never
                    // logged as unanswered. Once the download is
                    // complete, a genuine miss shows "Not available
                    // yet — please wait 40 minutes" AND is logged
                    // with type=book.
                    // Round 11 Area C (P2-1): the book-miss log used
                    // to await BEFORE isSearching cleared below, so
                    // an offline Firestore set().await froze Book
                    // Finder on its spinner. Decide here, log after
                    // the spinner clears (question-branch shape).
                    var logBookMiss = false
                    if (books.dataNotReady) {
                        downloadingNotice = if (isOnline) {
                            "Downloading, please wait."
                        } else {
                            "Internet needed to download the data. Please connect and try again."
                        }
                        // Fix 319: the data is not ready — start a sync
                        // pass now instead of waiting for the next app
                        // open (refresh() no-ops if a sync is already
                        // running).
                        com.example.qa.LocalDataSync.refresh(context)
                    } else if (books.searchFailed) {
                        errorMessage = "Could not search right now. Please try again."
                    } else if (books.entries.isEmpty()) {
                        logBookMiss = true
                    }
                    // Round 5 Area C (P2): re-check the token — a
                    // superseded search writes neither history nor
                    // the flag.
                    if (token == searchToken) {
                        history = AskHistoryStore.save(context, askMode, question)
                        isSearching = false
                    }
                    // Round 11 Area C (P2-1): spinner already clear;
                    // the log itself is time-bounded in the
                    // repository, so it can never freeze the dialog.
                    if (logBookMiss && token == searchToken) {
                        qaRepository.logUnanswered(question, type = "book")
                    }
                    // Fix 301: Stage 2a for a weak result runs inside
                    // rerankBooks (AI terms → second keyword pass →
                    // rerank); the miss path already ran it
                    // synchronously, so empty results never reach here.
                    // Fix 303 (offline rule, owner 15:10): the AI
                    // rerank is skipped offline — the keyword match
                    // shows directly.
                    if (isOnline && books.aiFindable && books.entries.isNotEmpty()) {
                        val reranked = runCatchingCancellable {
                            bookRepository.rerankBooks(question, books.entries)
                        }.getOrNull()
                        if (reranked != null && token == searchToken && page == 0) {
                            bookResults = reranked
                        }
                    }
                } else {
                    val outcome = qaRepository.searchKeyword(question)
                    if (token != searchToken) return@launch
                    results = outcome.entries
                    bookResults = emptyList()
                    showBooks = false
                    page = 0
                    searched = true
                    // Fix 282 (Round 13, R12-B-P2-3): the stored read
                    // failed — show the error, not "Not available yet",
                    // and do NOT log the question as unanswered: the
                    // answer may exist, the read just failed. (Round 13
                    // scope change: no live read any more — DI live
                    // search OFF by owner order 3 Dec 15:17 PKT — so
                    // the flag is the stored read alone.)
                    // Fix 303 (owner spec 15:06): while the data is
                    // still downloading (starter import, or File B),
                    // the search shows the downloading line (proper
                    // English) above the results — never "Not
                    // available yet", and never logged as unanswered.
                    if (outcome.dataNotReady || outcome.downloading) {
                        downloadingNotice = if (isOnline) {
                            "Downloading, please wait."
                        } else {
                            "Internet needed to download the data. Please connect and try again."
                        }
                        // Fix 319: the data is not ready — start a sync
                        // pass now instead of waiting for the next app
                        // open (refresh() no-ops if a sync is already
                        // running).
                        com.example.qa.LocalDataSync.refresh(context)
                    } else if (outcome.searchFailed) {
                        errorMessage = "Could not search right now. Please try again."
                    }
                    // Round 5 Area C (P2): re-check the token — a
                    // superseded search writes neither history nor
                    // the flag.
                    if (token == searchToken) {
                        history = AskHistoryStore.save(context, askMode, question)
                        isSearching = false
                    }
                    // Round 3 Area C: this search's OWN final
                    // entries for the unanswered decision below —
                    // the shared `results` state may already hold
                    // a newer search's outcome when Stage 2 lands.
                    var finalEntries = outcome.entries
                    // Fix 303 (offline rule, owner 15:10): Stage 2
                    // (AI find) is skipped offline — the keyword
                    // match shows directly.
                    if (isOnline && outcome.aiFindable) {
                        // Fix 301: Stage 2 — AI find in the background
                        // (same token/page guards as the rerank): 2a
                        // second keyword pass with AI terms, 2b
                        // wider-pool rerank. It replaces the plain
                        // rerank — 2b IS the rerank. It also runs when
                        // Stage 1 found nothing, so the unanswered
                        // log below waits for it instead of firing
                        // at once on an empty first pass.
                        val found = runCatchingCancellable {
                            qaRepository.aiFindAnswers(question, outcome.entries)
                        }.getOrNull()
                        if (found != null) {
                            finalEntries = found
                            if (token == searchToken && page == 0) {
                                results = found
                            }
                        }
                    }
                    // A normal empty result logs — after Stage 2, so a
                    // question Stage 2 answered is never logged.
                    // Fix 303 (owner spec 15:06): never log while the
                    // download is still running — the answer may be in
                    // the file, the phone just does not have it yet.
                    // Once the download is complete, a genuine miss is
                    // logged (type=question) and the empty state shows
                    // the 40-minute promise below.
                    if (token == searchToken && !outcome.searchFailed &&
                        !outcome.dataNotReady && !outcome.downloading &&
                        finalEntries.isEmpty()
                    ) {
                        qaRepository.logUnanswered(question)
                    }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (token == searchToken) {
                    errorMessage = "Could not search right now. Please try again."
                }
            } finally {
                // Round 5 Area C (P2): a superseded search must not
                // clear the newer search's spinner (that re-opened
                // runSearch while it was still running).
                if (token == searchToken) isSearching = false
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(dismissOnClickOutside = true)
    ) {
        Surface(
            color = palette.cardSurface,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .widthIn(max = 480.dp)
                .heightIn(max = 680.dp)
                .fillMaxWidth()
                .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
                .testTag("ask_dialog")
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Ask any question",
                        style = MaterialTheme.typography.titleMedium,
                        color = palette.onCard,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.testTag("ask_dialog_title")
                    )
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("ask_dialog_close")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "Close",
                            tint = palette.onCard
                        )
                    }
                }

                // Fix 308 (owner 6 Dec 2026, FINAL — half-and-half,
                // voice note 02:17 PKT): on EACH of the two header
                // lines only the FIRST half animates and the second half
                // stays static: "Found by AI" animates + ", not generated
                // by AI." is static, and "Want to add your notes,"
                // animates + "book or question?" is static. Each animated
                // span enters slower (~600ms fade + slide, once per open)
                // and keeps a strong pulse loop afterwards (alpha 1 ->
                // 0.35 plus a +/-2dp slide, ~900ms — Fix 309, owner
                // phone test 6 Dec 06:10 PKT: the old 1 -> 0.55
                // alpha-only pulse was invisible to him). ONE row: LEFT
                // the prompt text, RIGHT a SMALL "Contact us" black pill
                // (compact, NOT full-width). The header is shared, so
                // both lines, the row and the button show on the
                // mode-chooser screen AND in BOTH modes (Ask Question
                // and Book/Pdf).
                // Fix 309: the two header lines live in their own Column
                // with a 4dp gap (the outer Column stays 12dp) so the
                // Want row sits a bit higher, right under the Found line.
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    // Fix 310 (owner 6 Dec 2026, phone test 06:54 PKT —
                    // the fading animation IS now visible to him): BOTH
                    // header lines are slightly BOLDER (Bold on all four
                    // spans — "thoda sa mota", same size, colour, layout
                    // and animation).
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Fix 309: the pulse/slide loop lives on the
                        // AnimatedVisibility's OWN modifier — that is an
                        // outer graphicsLayer node, independent of the
                        // entrance fade (which animates the Text inside),
                        // so the loop can never be swallowed by the
                        // entrance. (A Box wrapper was tried first but
                        // does not compile: AnimatedVisibility only has
                        // RowScope/ColumnScope overloads, so it cannot be
                        // called inside a BoxScope.)
                        AnimatedVisibility(
                            visible = headerVisible,
                            modifier = Modifier.graphicsLayer {
                                alpha = aiNoteAlpha
                                translationX = aiNoteSlide
                            },
                            enter = fadeIn(animationSpec = tween(headerAnimMs)) +
                                slideInVertically(animationSpec = tween(headerAnimMs)) { it / 4 },
                            exit = fadeOut()
                        ) {
                            Text(
                                text = "Found by AI",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = palette.onCardSubtext,
                                modifier = Modifier.testTag("ask_dialog_ai_note")
                            )
                        }
                        Text(
                            text = ", not generated by AI.",
                            style = MaterialTheme.typography.labelMedium,
                            // Fix 312 (owner 6 Dec 2026 — Fix 310 made
                            // all four spans Bold, wrong): ONLY the
                            // animated halves are Bold. This static half
                            // is Normal.
                            fontWeight = FontWeight.Normal,
                            color = palette.onCardSubtext,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("ask_dialog_ai_note_rest")
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Fix 309: the prompt is a two-line Column with a
                        // CLEAN break after "notes," — line 1 is the
                        // animated span "Want to add your notes," (comma
                        // kept), line 2 is the static "book or question?"
                        // — so the text can never wrap mid-phrase again
                        // (owner phone test 6 Dec 06:10 PKT: "book or"
                        // ended line 1 and "question?" dangled alone).
                        Column(
                            modifier = Modifier.weight(1f)
                        ) {
                            AnimatedVisibility(
                                visible = headerVisible,
                                modifier = Modifier.graphicsLayer {
                                    alpha = contactPromptAlpha
                                    translationX = contactPromptSlide
                                },
                                enter = fadeIn(animationSpec = tween(headerAnimMs)) +
                                    slideInVertically(animationSpec = tween(headerAnimMs)) { it / 4 },
                                exit = fadeOut()
                            ) {
                                Text(
                                    text = "Want to add your notes,",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = palette.onCardSubtext,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.testTag("ask_contact_prompt")
                                )
                            }
                            Text(
                                text = "book or question?",
                                style = MaterialTheme.typography.labelMedium,
                                // Fix 312: static half — Normal, not
                                // Bold (see the "not generated" span).
                                fontWeight = FontWeight.Normal,
                                color = palette.onCardSubtext,
                                modifier = Modifier.testTag("ask_contact_prompt_rest")
                            )
                        }
                        BlackPillButton(
                            text = "Contact us",
                            onClick = { showContactSheet = true },
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                                horizontal = 16.dp,
                                vertical = 8.dp
                            ),
                            modifier = Modifier.testTag("ask_contact_us_button")
                        )
                    }
                }

                // Fix 251: mode chooser — the popup opens with two buttons.
                // Fix 261 (owner 3 Dec 07:49 PKT): both labels in proper
                // English — no Roman Urdu on the buttons.
                if (askMode == AskMode.NONE) {
                    BlackPillButton(
                        text = "Ask Question",
                        onClick = { askMode = AskMode.QUESTION },
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(
                            horizontal = 20.dp,
                            vertical = 12.dp
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("ask_mode_question_button")
                    )
                    WhiteBorderPillButton(
                        text = "Book/Pdf",
                        onClick = { askMode = AskMode.BOOK },
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(
                            horizontal = 20.dp,
                            vertical = 12.dp
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("ask_mode_book_button")
                    )
                    // Files system (owner order 25 Dec 2026):
                    // popup ki khaali jagah mein saari files ki
                    // list — title, andar kya hai, size, haalat.
                    // Download sirf user ke dabane par, progress
                    // wahiin; complete hotay hi sawalat Ask mein.
                    LibraryFilesSection(context = context)
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (askMode == AskMode.QUESTION) "Ask Question" else "Book/Pdf",
                            style = MaterialTheme.typography.labelLarge,
                            color = palette.onCard,
                            fontWeight = FontWeight.SemiBold
                        )
                        TextButton(
                            onClick = {
                                // Round 6 Area C (P2): Change
                                // supersedes ALL in-flight work —
                                // bump the token and reset every
                                // loading flag, or a search/topic/
                                // durood load landing after the mode
                                // switch wrote its results (and
                                // searched=true) into the chooser /
                                // the next mode.
                                searchToken += 1
                                isSearching = false
                                topicLoading = false
                                bookTopicLoading = false
                                duroodLoading = false
                                topicEntryLoading = false
                                downloadingNotice = null
                                askMode = AskMode.NONE
                                searched = false
                                results = emptyList()
                                bookResults = emptyList()
                                bookLangFilter = "ur"
                                errorMessage = null
                                page = 0
                                // Fix 289: leaving the mode also collapses
                                // every answer card.
                                expandedAnswers = emptySet()
                                // Fix 293: leaving the mode also leaves
                                // the topic view.
                                topicBookName = null
                                topicHeading = ""
                                topicRows = emptyList()
                                topicEntry = null
                                // Fix 294: leaving the mode also leaves
                                // the book topic view.
                                bookTopicQuery = null
                                bookTopicHeading = ""
                                bookTopicResults = emptyList()
                            },
                            modifier = Modifier.testTag("ask_mode_change_button")
                        ) {
                            Text(text = "Change", color = palette.onCardSubtext)
                        }
                    }
                }

                if (askMode != AskMode.NONE) {
                    // Fix 251: language picker above the search field —
                    // Urdu / English / Arabic, question mode only. The
                    // picked language is bold; the others are muted. One
                    // tap switches every shown answer.
                    if (askMode == AskMode.QUESTION) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Fix 277 (B-NEW-18): the picker lists only
                            // the languages in qa_config.languages.
                            configuredAnswerLangs(qaConfig).forEach { lang ->
                                TextButton(
                                    onClick = { answerLang = lang; langPickedManually = true },
                                    modifier = Modifier.testTag("ask_lang_${lang.name.lowercase()}")
                                ) {
                                    Text(
                                        text = lang.label,
                                        color = if (answerLang == lang) palette.onCard else palette.onCardSubtext,
                                        fontWeight = if (answerLang == lang) FontWeight.Bold else FontWeight.Normal
                                    )
                                }
                            }
                        }
                    }

                    // Fix 252: book language filter chips, under the search
                    // field in book mode — Urdu by default, All shows every
                    // language. Filters the results, not the query itself.
                    if (askMode == AskMode.BOOK) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            listOf("all" to "All", "ur" to "اردو", "en" to "English", "ar" to "عربی", "ps" to "پښتو").forEach { (code, label) ->
                                TextButton(
                                    onClick = { bookLangFilter = code; page = 0 },
                                    modifier = Modifier.testTag("ask_book_lang_$code")
                                ) {
                                    Text(
                                        text = label,
                                        color = if (bookLangFilter == code) palette.onCard else palette.onCardSubtext,
                                        fontWeight = if (bookLangFilter == code) FontWeight.Bold else FontWeight.Normal
                                    )
                                }
                            }
                        }
                    }

                    OutlinedTextField(
                        value = queryText,
                        onValueChange = {
                            queryText = it.truncateSurrogateSafe(MAX_ASK_QUERY_LENGTH)
                        },
                        placeholder = {
                            Text(
                                text = if (askMode == AskMode.BOOK) "Search a book…" else "Ask any question…"
                            )
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { runSearch() }),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("ask_dialog_search_field")
                    )

                    BlackPillButton(
                        text = if (isSearching) "Searching…" else "Search",
                        onClick = { runSearch() },
                        enabled = !isSearching && queryText.trim().isNotEmpty(),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(
                            horizontal = 20.dp,
                            vertical = 10.dp
                        ),
                        modifier = Modifier.testTag("ask_dialog_search_button")
                    )

                    // Fix 251: this mode's history, under the search field
                    // until a search runs. Tap re-runs that search, ×
                    // deletes one item, Clear all empties the list.
                    if (!searched) {
                        val modeHistory = history.filter { it.mode == askMode }
                        if (modeHistory.isNotEmpty()) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "Recent",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = palette.onCardSubtext,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    TextButton(
                                        onClick = {
                                            // Fix 277 (B-NEW-24): clears
                                            // only this mode's Recent
                                            // items, not the other mode's.
                                            history = AskHistoryStore.clearMode(context, askMode)
                                        },
                                        modifier = Modifier.testTag("ask_history_clear_all")
                                    ) {
                                        Text(text = "Clear all", color = palette.onCardSubtext)
                                    }
                                }
                                modeHistory.forEach { item ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                queryText = item.query
                                                runSearch(item.query)
                                            },
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = item.query,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = palette.onCard,
                                            maxLines = 1,
                                            modifier = Modifier.weight(1f)
                                        )
                                        IconButton(
                                            onClick = {
                                                history = AskHistoryStore.delete(context, item)
                                            },
                                            modifier = Modifier.testTag("ask_history_delete_item")
                                        ) {
                                            Icon(
                                                imageVector = Icons.Filled.Close,
                                                contentDescription = "Delete",
                                                tint = palette.onCardSubtext
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (isSearching) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.Center
                        ) {
                            CircularProgressIndicator(
                                color = palette.onCard,
                                modifier = Modifier.testTag("ask_dialog_loading")
                            )
                        }
                    }

                    errorMessage?.let { message ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.onCard,
                            modifier = Modifier.testTag("ask_dialog_error")
                        )
                    }

                    if (searched && !isSearching && errorMessage == null) {
                        // Fix 293: the topic view replaces the results
                        // area — it is NOT a top-level list (owner
                        // order): it only opens from an answer card's
                        // topic button, and Back returns to the search
                        // results exactly as they were.
                        if (topicBookName != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = topicHeading.ifBlank { topicBookName ?: "" },
                                    style = MaterialTheme.typography.titleMedium,
                                    color = palette.onCard,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("ask_topic_heading")
                                )
                                TextButton(
                                    onClick = {
                                        // Round 7 Area C (P3): Back
                                        // supersedes every in-flight
                                        // load and resets every
                                        // loading flag (see
                                        // supersedeInFlightAskWork).
                                        supersedeInFlightAskWork()
                                        topicBookName = null
                                        topicHeading = ""
                                        topicRows = emptyList()
                                        topicEntry = null
                                    },
                                    modifier = Modifier.testTag("ask_topic_back_button")
                                ) {
                                    Text(text = "← Back", color = palette.onCard)
                                }
                            }
                            // Fix 293: an opened question shows the same
                            // answer card as a search hit (same buttons,
                            // same state). Its Back returns to the
                            // question list, not to the search results.
                            val topicOpenEntry = topicEntry
                            if (topicOpenEntry != null) {
                                QaAnswerCard(
                                    entry = topicOpenEntry,
                                    titleText = titleText(topicOpenEntry),
                                    questionText = questionText(topicOpenEntry),
                                    answerText = answerText(topicOpenEntry),
                                    referenceText = referenceText(topicOpenEntry),
                                    answerLang = answerLang,
                                    isExpanded = topicOpenEntry.id in expandedAnswers,
                                    onToggleExpand = {
                                        expandedAnswers = if (topicOpenEntry.id in expandedAnswers) {
                                            expandedAnswers - topicOpenEntry.id
                                        } else {
                                            expandedAnswers + topicOpenEntry.id
                                        }
                                    },
                                    isMainAnswer = false,
                                    shareLabel = qaConfig.shareLabel,
                                    onCopy = { copyAnswer(topicOpenEntry) },
                                    onShare = { shareAnswer(topicOpenEntry) },
                                    duroodButtonLabel = topicOpenEntry.linkedDuroodLabel,
                                    onViewDurood = if (topicOpenEntry.linkedDuroodId.isBlank()) {
                                        null
                                    } else {
                                        { openDurood(topicOpenEntry) }
                                    },
                                    onDownloadBook = if (topicOpenEntry.bookDownloadUrl.isBlank()) {
                                        null
                                    } else {
                                        { openLink(topicOpenEntry.bookDownloadUrl) }
                                    },
                                    onTopic = if (topicOpenEntry.bookName.isBlank()) {
                                        null
                                    } else {
                                        { openTopic(topicOpenEntry) }
                                    },
                                    onReadPage = if (topicOpenEntry.bookPageUrl.isBlank()) {
                                        null
                                    } else {
                                        { openLink(topicOpenEntry.bookPageUrl) }
                                    }
                                )
                                TextButton(
                                    onClick = {
                                        // Round 7 Area C (P3): back to
                                        // the question list also
                                        // supersedes a Durood load
                                        // started from this entry —
                                        // it must not pop over the
                                        // list or stick duroodLoading.
                                        supersedeInFlightAskWork()
                                        topicEntry = null
                                    },
                                    modifier = Modifier.testTag("ask_topic_entry_back_button")
                                ) {
                                    Text(text = "← Back to questions", color = palette.onCardSubtext)
                                }
                            } else if (topicEntryLoading) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.Center
                                ) {
                                    CircularProgressIndicator(
                                        color = palette.onCard,
                                        modifier = Modifier.testTag("ask_topic_entry_loading")
                                    )
                                }
                            } else if (topicLoading) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.Center
                                ) {
                                    CircularProgressIndicator(
                                        color = palette.onCard,
                                        modifier = Modifier.testTag("ask_topic_loading")
                                    )
                                }
                            } else if (topicRows.isEmpty()) {
                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = "Not available yet",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = palette.onCard,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.testTag("ask_dialog_not_available")
                                    )
                                    Text(
                                        text = qaConfig.emptyStateText,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = palette.onCardSubtext
                                    )
                                }
                            } else {
                                val topicCountText = when (answerLang) {
                                    QaAnswerLang.URDU -> "${topicRows.size} سوالات"
                                    QaAnswerLang.ENGLISH -> "${topicRows.size} questions"
                                    QaAnswerLang.ARABIC -> "${topicRows.size} أَسْئِلَةٌ"
                                }
                                Text(
                                    text = topicCountText,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = palette.onCardSubtext,
                                    modifier = Modifier.testTag("ask_topic_count")
                                )
                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    topicRows.forEach { row ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable { openTopicEntry(row) }
                                                .testTag("ask_topic_question_row"),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = topicRowTitle(row, answerLang),
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = palette.onCard,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                        }
                                    }
                                }
                            }
                        } else if (bookTopicQuery != null) {
                            // Fix 294: the book topic view — every book
                            // on the tapped book's topic. Same shape as
                            // the Fix 293 Q&A topic view: heading +
                            // Back, loading, empty state, count, then
                            // the books (the same BookCard, Download
                            // included). The search results underneath
                            // are untouched — Back returns to them.
                            // The language filter chips above apply here
                            // too, exactly as on the search results.
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = bookTopicHeading.ifBlank { bookTopicQuery ?: "" },
                                    style = MaterialTheme.typography.titleMedium,
                                    color = palette.onCard,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("book_topic_heading")
                                )
                                TextButton(
                                    onClick = {
                                        // Round 7 Area C (P3): book
                                        // topic Back supersedes its
                                        // in-flight load/rerank and
                                        // resets every loading flag —
                                        // it bumped no token before,
                                        // so the load landed after
                                        // Back and bookTopicLoading
                                        // could stick true forever.
                                        supersedeInFlightAskWork()
                                        bookTopicQuery = null
                                        bookTopicHeading = ""
                                        bookTopicResults = emptyList()
                                    },
                                    modifier = Modifier.testTag("book_topic_back_button")
                                ) {
                                    Text(text = "← Back", color = palette.onCard)
                                }
                            }
                            val langTopicBooks = if (bookLangFilter == "all") {
                                bookTopicResults
                            } else {
                                bookTopicResults.filter { it.language == bookLangFilter }
                            }
                            // Round 1 Area C: same other-language
                            // fallback as the main book results.
                            val topicLangFallback =
                                langTopicBooks.isEmpty() && bookTopicResults.isNotEmpty()
                            val topicBooks =
                                if (topicLangFallback) bookTopicResults else langTopicBooks
                            if (topicLangFallback && !bookTopicLoading) {
                                Text(
                                    text = "No books in the selected language — showing other languages.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = palette.onCardSubtext,
                                    modifier = Modifier.testTag("book_topic_lang_fallback_notice")
                                )
                            }
                            if (bookTopicLoading) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.Center
                                ) {
                                    CircularProgressIndicator(
                                        color = palette.onCard,
                                        modifier = Modifier.testTag("book_topic_loading")
                                    )
                                }
                            } else if (topicBooks.isEmpty()) {
                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = "Not available yet",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = palette.onCard,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.testTag("ask_dialog_not_available")
                                    )
                                    Text(
                                        text = qaConfig.emptyStateText,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = palette.onCardSubtext
                                    )
                                }
                            } else {
                                val bookTopicCountText = when (answerLang) {
                                    QaAnswerLang.URDU -> "${topicBooks.size} کتابیں"
                                    QaAnswerLang.ENGLISH -> "${topicBooks.size} books"
                                    QaAnswerLang.ARABIC -> "${topicBooks.size} كُتُبٌ"
                                }
                                Text(
                                    text = bookTopicCountText,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = palette.onCardSubtext,
                                    modifier = Modifier.testTag("book_topic_count")
                                )
                                topicBooks.forEach { entry ->
                                    BookCard(
                                        entry = entry,
                                        onDownload = { openLink(entry.downloadUrl) },
                                        answerLang = answerLang,
                                        // Fix 298: hide the topic pill when
                                        // the book has no topic query — the
                                        // tap was a dead tap (openBookTopic
                                        // returned silently on blank).
                                        onTopic = if (bookRepository.topicQueryFor(entry).isNotBlank()) { { openBookTopic(entry) } } else null
                                    )
                                }
                            }
                        } else if (showBooks) {
                            // Fix 303 (owner spec 15:06): the
                            // downloading line sits above the results
                            // and never hides them — while File B is
                            // still coming, the user waits instead of
                            // thinking the book is missing.
                            downloadingNotice?.let { notice ->
                                Text(
                                    text = notice,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = palette.onCard,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("ask_dialog_downloading")
                                )
                            }
                            if (bookLangFallback) {
                                Text(
                                    text = "No books in the selected language — showing other languages.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = palette.onCardSubtext,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("ask_book_lang_fallback_notice")
                                )
                            }
                            if (filteredBookResults.isEmpty()) {
                                // Fix 303: "Not available yet" only
                                // shows once the download is complete —
                                // while it is still downloading, the
                                // line above is the whole message.
                                if (downloadingNotice == null) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = "Not available yet",
                                            style = MaterialTheme.typography.titleMedium,
                                            color = palette.onCard,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier.testTag("ask_dialog_not_available")
                                        )
                                        Text(
                                            text = "Please wait 40 minutes, اِنْ شَاءَ اللّٰهُ.",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = palette.onCardSubtext
                                        )
                                    }
                                }
                            } else {
                                bookPageEntries.forEach { entry ->
                                    BookCard(
                                        entry = entry,
                                        onDownload = { openLink(entry.downloadUrl) },
                                        answerLang = answerLang,
                                        // Fix 298: hide the topic pill when
                                        // the book has no topic query — the
                                        // tap was a dead tap (openBookTopic
                                        // returned silently on blank).
                                        onTopic = if (bookRepository.topicQueryFor(entry).isNotBlank()) { { openBookTopic(entry) } } else null
                                    )
                                }
                                if (bookTotalPages > 1) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (page > 0) {
                                            TextButton(
                                                onClick = { page-- },
                                                modifier = Modifier.testTag("ask_book_back_button")
                                            ) {
                                                Text(text = "Back", color = palette.onCard)
                                            }
                                        } else {
                                            Spacer(modifier = Modifier.weight(1f))
                                        }
                                        Text(
                                            text = "Showing ${page * QA_PAGE_SIZE + 1}–${page * QA_PAGE_SIZE + bookPageEntries.size} of ${filteredBookResults.size}",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = palette.onCardSubtext
                                        )
                                        if (page < bookTotalPages - 1) {
                                            TextButton(
                                                onClick = { page++ },
                                                modifier = Modifier.testTag("ask_book_next_button")
                                            ) {
                                                Text(text = "Next", color = palette.onCard)
                                            }
                                        } else {
                                            Spacer(modifier = Modifier.weight(1f))
                                        }
                                    }
                                }
                            }
                        } else {
                            // Fix 303 (owner spec 15:06): the
                            // downloading line sits above the results
                            // and never hides them — while the data is
                            // still coming, the user waits instead of
                            // thinking the answer is missing.
                            downloadingNotice?.let { notice ->
                                Text(
                                    text = notice,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = palette.onCard,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("ask_dialog_downloading")
                                )
                            }
                            if (results.isEmpty()) {
                                // Fix 303: "Not available yet" only
                                // shows once the download is complete —
                                // while it is still downloading, the
                                // line above is the whole message. The
                                // 40-minute promise is the empty-state
                                // text now (owner spec 15:06, proper
                                // English; اِنْ شَاءَ اللّٰهُ stays
                                // Arabic with airaab, never Roman).
                                if (downloadingNotice == null) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = "Not available yet",
                                            style = MaterialTheme.typography.titleMedium,
                                            color = palette.onCard,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier.testTag("ask_dialog_not_available")
                                        )
                                        Text(
                                            text = "Please wait 40 minutes, اِنْ شَاءَ اللّٰهُ.",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = palette.onCardSubtext
                                        )
                                    }
                                }
                            } else {
                            pageEntries.forEachIndexed { index, entry ->
                                QaAnswerCard(
                                    entry = entry,
                                    titleText = titleText(entry),
                                    questionText = questionText(entry),
                                    answerText = answerText(entry),
                                    referenceText = referenceText(entry),
                                    answerLang = answerLang,
                                    isExpanded = entry.id in expandedAnswers,
                                    onToggleExpand = {
                                        expandedAnswers = if (entry.id in expandedAnswers) {
                                            expandedAnswers - entry.id
                                        } else {
                                            expandedAnswers + entry.id
                                        }
                                    },
                                    isMainAnswer = page == 0 && index == 0,
                                    shareLabel = qaConfig.shareLabel,
                                    onCopy = { copyAnswer(entry) },
                                    onShare = { shareAnswer(entry) },
                                    // Fix 270: "View Durood-e-Taj" — only
                                    // when the entry links a Durood.
                                    duroodButtonLabel = entry.linkedDuroodLabel,
                                    onViewDurood = if (entry.linkedDuroodId.isBlank()) {
                                        null
                                    } else {
                                        { openDurood(entry) }
                                    },
                                    // Fix 292: "Download Book" — only
                                    // when the entry carries the source
                                    // book's download link.
                                    onDownloadBook = if (entry.bookDownloadUrl.isBlank()) {
                                        null
                                    } else {
                                        { openLink(entry.bookDownloadUrl) }
                                    },
                                    // Fix 293: "More on this topic" —
                                    // every question of this entry's
                                    // book, in place of the results.
                                    onTopic = if (entry.bookName.isBlank()) {
                                        null
                                    } else {
                                        { openTopic(entry) }
                                    },
                                    // Fix 293: "Read this page" — the
                                    // exact reader page the answer came
                                    // from. Only when the entry carries
                                    // the link (blank until the backfill
                                    // lands).
                                    onReadPage = if (entry.bookPageUrl.isBlank()) {
                                        null
                                    } else {
                                        { openLink(entry.bookPageUrl) }
                                    }
                                )
                            }
                            if (totalPages > 1) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (page > 0) {
                                        TextButton(
                                            onClick = { page-- },
                                            modifier = Modifier.testTag("ask_dialog_back_button")
                                        ) {
                                            Text(text = "Back", color = palette.onCard)
                                        }
                                    } else {
                                        Spacer(modifier = Modifier.weight(1f))
                                    }
                                    Text(
                                        text = "Showing ${page * QA_PAGE_SIZE + 1}–${page * QA_PAGE_SIZE + pageEntries.size} of ${results.size}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = palette.onCardSubtext
                                    )
                                    if (page < totalPages - 1) {
                                        TextButton(
                                            onClick = { page++ },
                                            modifier = Modifier.testTag("ask_dialog_next_button")
                                        ) {
                                            Text(text = "Next", color = palette.onCard)
                                        }
                                    } else {
                                        Spacer(modifier = Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                        // Fix 303: closes the outer `else` opened above
                        // for the downloading line (the `if
                        // (results.isEmpty())` / cards `else` pair
                        // sits inside it).
                        }
                    }
                }
            }
        }
    }

    // Fix 307 (owner 5 Dec 2026): the Contact us sheet — heading, one
    // STATIC line (owner order: never animated — the button already drew
    // the attention), and an "Open Channel" pill that opens the Rza
    // Official WhatsApp channel. No phone number anywhere in the app.
    // The open reuses openLink, so offline it toasts "Internet is not
    // available" instead of opening a browser that goes nowhere.
    if (showContactSheet) {
        Dialog(
            onDismissRequest = { showContactSheet = false },
            properties = DialogProperties(dismissOnClickOutside = true)
        ) {
            Surface(
                color = palette.cardSurface,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .widthIn(max = 480.dp)
                    .fillMaxWidth()
                    .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
                    .testTag("ask_contact_sheet")
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Contact us",
                            style = MaterialTheme.typography.titleMedium,
                            color = palette.onCard,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.testTag("ask_contact_sheet_title")
                        )
                        IconButton(
                            onClick = { showContactSheet = false },
                            modifier = Modifier.testTag("ask_contact_sheet_close")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = "Close",
                                tint = palette.onCard
                            )
                        }
                    }

                    Text(
                        text = "Want to add your notes, book or question? Contact us.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.onCard,
                        modifier = Modifier.testTag("ask_contact_sheet_line")
                    )

                    BlackPillButton(
                        text = "Open Channel",
                        onClick = {
                            showContactSheet = false
                            openLink(RZA_OFFICIAL_CHANNEL_URL)
                        },
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(
                            horizontal = 20.dp,
                            vertical = 12.dp
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("ask_contact_open_channel_button")
                    )
                }
            }
        }
    }

    // Fix 270: the Durood dialog sits above the main popup — opened by
    // the answer card's "View Durood-e-Taj" button, closed by its own
    // Close button or a tap outside.
    duroodDialogEntry?.let { linked ->
        DuroodTextDialog(
            entry = linked,
            onCopy = { copyDuroodText(linked) },
            onDismiss = { duroodDialogEntry = null }
        )
    }
}

// Fix 251: answer card — the entry's title on top (when seeded), the
// answer with **bold** main lines, the reference in the picked language,
// and Copy / "Share to your bro" as small black pill buttons.
// Fix 270: when the answer mentions a Durood, a third pill ("View
// Durood-e-Taj") opens the Durood's own Arabic text — the user never
// needs a book to read what the answer tells him to recite.
@Composable
private fun QaAnswerCard(
    entry: QaEntry,
    titleText: String,
    questionText: String = "",
    answerText: String,
    referenceText: String,
    // Fix 289 (Read more / Read less): the picked language (button
    // labels follow it) and this card's expand state, keyed by entry id
    // in the parent dialog — expanding one card never expands another.
    answerLang: QaAnswerLang,
    isExpanded: Boolean,
    onToggleExpand: () -> Unit,
    isMainAnswer: Boolean,
    shareLabel: String,
    onCopy: () -> Unit,
    onShare: () -> Unit,
    duroodButtonLabel: String = "",
    onViewDurood: (() -> Unit)? = null,
    // Fix 292 (owner 4 Dec 2026): "Download Book" — opens the source
    // book's download link; null when the entry carries no link, so
    // the button simply does not appear.
    onDownloadBook: (() -> Unit)? = null,
    // Fix 293 (owner 4 Dec 2026): "More on this topic" — opens every
    // question of this entry's book; null when the entry has no book,
    // so the button simply does not appear.
    onTopic: (() -> Unit)? = null,
    // Fix 293: "Read this page" — the exact reader page the answer came
    // from; null when the entry carries no page link yet.
    onReadPage: (() -> Unit)? = null
) {
    val palette = AppThemeColors.palette
    Surface(
        color = palette.cardSurface,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, palette.hairline, RoundedCornerShape(12.dp))
            .testTag(if (isMainAnswer) "ask_answer_main" else "ask_answer_related")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (titleText.isNotBlank()) {
                Text(
                    text = titleText,
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.onCard,
                    fontWeight = FontWeight.Bold
                )
            }
            if (isMainAnswer) {
                Text(
                    text = "BEST ANSWER",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.onCardSubtext,
                    fontWeight = FontWeight.Bold
                )
            }
            // Fix 277 (B-NEW-5): the card Q line — the picked-language
            // question, never Roman Urdu; hidden when unseeded in every
            // language. (On re-read the card had NO Q line at all — the
            // Roman fallback only reached the user via the share text —
            // so the line is added here with the fixed fallback.)
            // Fix 292: derived titles are now the verbatim question in
            // the data, so the card would show the question twice
            // (title + "Q:" line) — hide the Q line when it duplicates
            // the title. The title stays as the heading.
            // Fix 298: strip trailing punctuation before comparing, or
            // a trailing "؟"/"." shows the question twice.
            val normQuestion = stripBoldMarkers(questionText).trim().trimEnd('؟', '?', '.', '!', ':', '؛').lowercase()
            val normTitle = stripBoldMarkers(titleText).trim().trimEnd('؟', '?', '.', '!', ':', '؛').lowercase()
            if (questionText.isNotBlank() && normQuestion != normTitle
            ) {
                Text(
                    text = "Q: $questionText",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.onCardSubtext,
                    fontWeight = FontWeight.SemiBold
                )
            }
            // Fix 289 (Read more / Read less): a long answer shows a
            // preview first; the button expands the full answer in
            // place. Short answers render exactly as before — no button.
            // Copy / Share still use the full answer (formatCopyText /
            // formatAnswerText read answerText, never this preview).
            val isLongAnswer = stripBoldMarkers(answerText).length > ANSWER_PREVIEW_LIMIT
            val shownAnswer = if (isLongAnswer && !isExpanded) {
                previewText(answerText) + "…"
            } else {
                answerText
            }
            Text(
                text = parseBold(shownAnswer),
                style = MaterialTheme.typography.bodyLarge,
                color = palette.onCard
            )
            if (isLongAnswer) {
                val (moreLabel, lessLabel) = when (answerLang) {
                    QaAnswerLang.URDU -> "مزید پڑھیں" to "کم دکھائیں"
                    QaAnswerLang.ENGLISH -> "Read more" to "Read less"
                    QaAnswerLang.ARABIC -> "اِقْرَأِ الْمَزِيدَ" to "اِقْرَأْ أَقَلَّ"
                }
                TextButton(
                    onClick = onToggleExpand,
                    modifier = Modifier.testTag("ask_answer_read_more_button")
                ) {
                    Text(
                        text = if (isExpanded) lessLabel else moreLabel,
                        color = palette.onCard,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
            // Fix 293 (owner 4 Dec 07:21 PKT): "Read this page" — a subtle
            // underlined text link right under the answer / Read More
            // button (not below the action row): the exact reader page
            // this answer came from, so the user taps it and reads on
            // forward or backward from that page. Only when the entry
            // carries the link; blank until the backfill lands.
            if (onReadPage != null) {
                val readPageLabel = when (answerLang) {
                    QaAnswerLang.URDU -> "اس صفحے پر پڑھیں"
                    QaAnswerLang.ENGLISH -> "Read this page"
                    QaAnswerLang.ARABIC -> "اِقْرَأْ هٰذِهِ الصَّفْحَةَ"
                }
                Text(
                    text = readPageLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.onCard,
                    fontWeight = FontWeight.SemiBold,
                    textDecoration = TextDecoration.Underline,
                    modifier = Modifier
                        .clickable { onReadPage() }
                        .testTag("ask_answer_read_page_link")
                )
            }
            // Durood in Ask (owner order 12 Dec 2026): 37 of the 136
            // posters carry no hawala — those entries keep a blank
            // reference (never an invented one) and the Source line
            // hides instead of showing an empty "Source:". Every
            // book Q&A carries a reference, so existing cards are
            // unchanged.
            if (referenceText.isNotBlank()) {
                Text(
                    text = "Source: $referenceText",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.onCardSubtext
                )
            }
            // Fix 292: three pills in one row — Copy, Share, Download
            // Book. The row scrolls horizontally on narrow phones, so
            // no button is ever shrunk to fit.
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                BlackPillButton(
                    text = "Copy",
                    onClick = onCopy,
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(
                        horizontal = 14.dp,
                        vertical = 8.dp
                    ),
                    modifier = Modifier.testTag("ask_answer_copy_button")
                )
                BlackPillButton(
                    text = shareLabel,
                    onClick = onShare,
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(
                        horizontal = 14.dp,
                        vertical = 8.dp
                    ),
                    modifier = Modifier.testTag("ask_answer_share_button")
                )
                // Fix 292: "Download Book" — the source book's download
                // link, right beside Share. Only when the entry
                // carries a link; the label follows the card language.
                if (onDownloadBook != null) {
                    val downloadBookLabel = when (answerLang) {
                        QaAnswerLang.URDU -> "کتاب ڈاؤن لوڈ کریں"
                        QaAnswerLang.ENGLISH -> "Download Book"
                        QaAnswerLang.ARABIC -> "تَنْزِيلُ الْكِتَابِ"
                    }
                    BlackPillButton(
                        text = downloadBookLabel,
                        onClick = onDownloadBook,
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(
                            horizontal = 14.dp,
                            vertical = 8.dp
                        ),
                        modifier = Modifier.testTag("ask_answer_download_book_button")
                    )
                }
                // Fix 293: "More on this topic" — every question of
                // this entry's book. Fourth pill, right after Download
                // Book, in the same scrollable row.
                if (onTopic != null) {
                    val topicLabel = when (answerLang) {
                        QaAnswerLang.URDU -> "اس موضوع پر مزید"
                        QaAnswerLang.ENGLISH -> "More on this topic"
                        QaAnswerLang.ARABIC -> "الْمَزِيدُ حَوْلَ هٰذَا الْمَوْضُوعِ"
                    }
                    BlackPillButton(
                        text = topicLabel,
                        onClick = onTopic,
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(
                            horizontal = 14.dp,
                            vertical = 8.dp
                        ),
                        modifier = Modifier.testTag("ask_answer_topic_button")
                    )
                }
                if (onViewDurood != null && duroodButtonLabel.isNotBlank()) {
                    BlackPillButton(
                        text = duroodButtonLabel,
                        onClick = onViewDurood,
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(
                            horizontal = 14.dp,
                            vertical = 8.dp
                        ),
                        modifier = Modifier.testTag("ask_answer_view_durood_button")
                    )
                }
            }
        }
    }
}

// Fix 270: the Durood dialog — the linked Durood entry's full Arabic
// text (with airaab, exactly as seeded from the book) + its reference.
// Copy takes the text; Close dismisses. The dialog lives in the parent
// composable's state (duroodDialogEntry); this card only renders it.
@Composable
private fun DuroodTextDialog(
    entry: QaEntry,
    onCopy: () -> Unit,
    onDismiss: () -> Unit
) {
    val palette = AppThemeColors.palette
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(dismissOnClickOutside = true)
    ) {
        Surface(
            color = palette.cardSurface,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .widthIn(max = 480.dp)
                .heightIn(max = 680.dp)
                .fillMaxWidth()
                .border(1.dp, palette.hairline, RoundedCornerShape(16.dp))
                .testTag("durood_dialog")
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = entry.title.ifBlank { entry.bookName },
                        style = MaterialTheme.typography.titleMedium,
                        color = palette.onCard,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.testTag("durood_dialog_title")
                    )
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("durood_dialog_close")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "Close",
                            tint = palette.onCard
                        )
                    }
                }
                Text(
                    text = duroodDialogBodyText(entry),
                    style = MaterialTheme.typography.bodyLarge,
                    color = palette.onCard,
                    modifier = Modifier.testTag("durood_dialog_text")
                )
                // Round 10 Area C (P3-5): hide the Source line
                // on a blank hawala, like the answer card does.
                sourceLineOrNull(entry.reference)?.let { sourceLine ->
                    Text(
                        text = sourceLine,
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.onCardSubtext
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    BlackPillButton(
                        text = "Copy",
                        onClick = onCopy,
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(
                            horizontal = 14.dp,
                            vertical = 8.dp
                        ),
                        modifier = Modifier.testTag("durood_dialog_copy_button")
                    )
                }
            }
        }
    }
}

// Round 14 Area C (P3-5): bounded display — a stored
// Infinity/mega size or a -5 / 999999999999 volume (rows
// imported before the import clamp) never renders raw.
// Round 28 Area C (P3): a sub-1 MB sizeMB (0.5 MB with no
// sizeBytes) rendered BLANK, and a tiny sizeBytes (500)
// rendered "0 KB" — both read as "no size / empty book".
// A positive sizeMB now shows as KB below 1 MB (the
// existing integer-KB style), and any positive byte count
// shows at least "1 KB".
internal fun bookSizeText(entry: BookEntry): String {
    val sizeMB = clampBookSizeMB(entry.sizeMB)
    val sizeBytes = clampBookSizeBytes(entry.sizeBytes)
    return when {
        sizeMB >= 1.0 -> "%.1f MB".format(sizeMB)
        sizeMB > 0.0 -> "${(sizeMB * 1024).toInt().coerceAtLeast(1)} KB"
        sizeBytes > 0 -> "${(sizeBytes / 1024).coerceAtLeast(1)} KB"
        else -> ""
    }
}

internal fun bookVolumeLabel(entry: BookEntry): String? {
    val num = boundedBookVolumeNumber(entry.volume)
    if (num != null) return "Jild $num"
    // Round 35 Area C (F4): combined shows whole —
    // "Jild 3/4", never the truncated "Jild 3".
    combinedBookVolumeLabel(entry.volume)?.let { return it }
    // Non-numeric short label shows as-is; an out-of-range
    // numeric volume is dropped by normalizeBookVolume.
    return normalizeBookVolume(entry.volume)
}

// Fix 249 (Book PDF Finder, 2 Dec 2026): one book result card.
// Display order is the owner's: the book's name first, then the year
// right after it ("Book Name — First year"), then the size, so every
// student sees at a glance which year the book belongs to and how big
// the download is.
// Fix 252: View is gone (owner order — Download only, as a black pill);
// Dawat-e-Islami books show their cover on the left, and every card
// carries a language badge (اردو / English / عربی).
// Fix 294: `onTopic` adds the "More on this topic" pill beside Download
// (same black pill, same row) — tapping it shows every book on this
// book's topic. The pills sit in a horizontally scrollable row so a
// narrow phone never clips them (the Urdu label is long); the language
// badge stays pinned on the left.
@Composable
private fun BookCard(
    entry: BookEntry,
    onDownload: () -> Unit,
    answerLang: QaAnswerLang,
    onTopic: (() -> Unit)? = null
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val palette = AppThemeColors.palette
    val typeLabel = when (entry.type) {
        "sharh" -> "Sharh"
        "notes" -> "Notes"
        "past_paper" -> "Past Paper"
        "guide" -> "Guide"
        "audio" -> "Audio"
        else -> "Book"
    }
    val sizeText = bookSizeText(entry)
    // Title first, then the English year right after it.
    // Fix 277 (B-NEW-17): the volume is shown too ("Jild 2") — two
    // volumes of one book were indistinguishable in the list. A
    // bare-digits volume ("2") and a prefixed one ("جلد 2") both render
    // as "Jild 2"; an unparseable volume string is shown as-is.
    val volumeLabel = bookVolumeLabel(entry)
    val subtitle = listOfNotNull(
        entry.year?.takeIf { it.isNotBlank() && it != "null" },
        volumeLabel?.takeIf { it.isNotBlank() && it != "null" },
        typeLabel,
        sizeText.ifBlank { null }
    ).joinToString(" • ")
    // Round 1 Area C: Pashto books exist in the catalog (language
    // "ps") and were badged اردو; an unknown code shows itself
    // instead of a wrong Urdu label.
    val langLabel = when (entry.language) {
        "ar" -> "عربی"
        "en" -> "English"
        "ps" -> "پښتو"
        "ur", "" -> "اردو"
        else -> entry.language.uppercase()
    }
    Surface(
        color = palette.cardSurface,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, palette.hairline, RoundedCornerShape(12.dp))
            .testTag("ask_book_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Round 11 Area C (P3-6): cover URLs come from the
                // data file — strict HTTPS only (same allowlist as
                // Ask links), never http/file/content/intent loads.
                if (isAllowedAskLink(entry.coverUrl)) {
                    AsyncImage(
                        model = percentEncodeNonAsciiUrlSuffix(
                            entry.coverUrl
                        ) ?: entry.coverUrl.trim(),
                        // Round 43 Area C: shared
                        // singleton loader, keyed
                        // remember — never per-card.
                        imageLoader = remember(context) {
                            safeAnnouncementImageLoader(context)
                        },
                        contentDescription = entry.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(56.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(palette.subtleSurface)
                            .testTag("ask_book_cover")
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = entry.title,
                        style = MaterialTheme.typography.bodyLarge,
                        color = palette.onCard,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.onCardSubtext
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    color = palette.subtleSurface,
                    shape = RoundedCornerShape(999.dp)
                ) {
                    Text(
                        text = langLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.onCardSubtext,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
                Row(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Fix 294: "More on this topic" — every book on
                    // this book's topic. Same black pill as Download.
                    if (onTopic != null) {
                        val topicLabel = when (answerLang) {
                            QaAnswerLang.URDU -> "اس موضوع پر مزید"
                            QaAnswerLang.ENGLISH -> "More on this topic"
                            QaAnswerLang.ARABIC -> "الْمَزِيدُ حَوْلَ هٰذَا الْمَوْضُوعِ"
                        }
                        BlackPillButton(
                            text = topicLabel,
                            onClick = onTopic,
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                                horizontal = 14.dp,
                                vertical = 8.dp
                            ),
                            modifier = Modifier.testTag("book_topic_button")
                        )
                    }
                    BlackPillButton(
                        text = "Download",
                        onClick = onDownload,
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(
                            horizontal = 14.dp,
                            vertical = 8.dp
                        ),
                        modifier = Modifier.testTag("ask_book_download_button")
                    )
                }
            }
        }
    }
}


// Files system (25 Dec 2026): Ask popup ke chooser ke neeche
// files list. Strict black-and-white, pill buttons — baqi app
// jaisa hi style.
@Composable
private fun LibraryFilesSection(context: Context) {
    val palette = AppThemeColors.palette
    val rows by LibraryFiles.rows.collectAsState()
    val loading by LibraryFiles.loading.collectAsState()
    val important by LibraryFiles.importantUpdate.collectAsState()
    val starterProgress by com.example.qa.LocalDataSync.downloadProgress.collectAsState()

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "Files",
            style = MaterialTheme.typography.labelLarge,
            color = palette.onCard,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.testTag("library_files_heading")
        )
        important?.let { file ->
            Text(
                text = "Important update: ${file.title} — please update this file.",
                style = MaterialTheme.typography.labelMedium,
                color = palette.onCard,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, palette.onCard, RoundedCornerShape(12.dp))
                    .padding(12.dp)
                    .testTag("library_important_update")
            )
        }
        if (rows.isEmpty()) {
            Text(
                text = if (loading) "Loading files…" else "Files list load nahi ho saki. Net check karein.",
                style = MaterialTheme.typography.labelMedium,
                color = palette.onCardSubtext,
                modifier = Modifier.testTag("library_files_empty")
            )
        }
        rows.forEach { row ->
            val file = row.file
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, palette.hairline, RoundedCornerShape(12.dp))
                    .padding(12.dp)
                    .testTag("library_file_${file.id}"),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = file.title,
                        style = MaterialTheme.typography.labelLarge,
                        color = palette.onCard,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    val badge = when {
                        file.important &&
                            row.state == LibraryFiles.FileState.UPDATE_AVAILABLE -> "IMPORTANT"
                        row.state == LibraryFiles.FileState.UPDATE_AVAILABLE -> "UPDATE"
                        row.isNew -> "NEW"
                        else -> null
                    }
                    if (badge != null) {
                        Text(
                            text = badge,
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.cardSurface,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .background(palette.onCard, RoundedCornerShape(50))
                                .padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
                if (file.description.isNotBlank()) {
                    Text(
                        text = file.description,
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.onCardSubtext
                    )
                }
                Text(
                    text = "${file.entries} entries • ${LibraryFiles.formatSize(file.bytes)} • v${file.version}",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.onCardSubtext
                )
                when (row.state) {
                    LibraryFiles.FileState.DOWNLOADED -> Text(
                        text = "Downloaded ✓",
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.onCard,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.testTag("library_file_${file.id}_downloaded")
                    )
                    LibraryFiles.FileState.QUEUED -> Text(
                        text = "Queued — pehli file khatam hotay hi khud start ho jayegi",
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.onCardSubtext,
                        modifier = Modifier.testTag("library_file_${file.id}_queued")
                    )
                    LibraryFiles.FileState.DOWNLOADING -> {
                        val percent = if (file.id == LibraryFiles.STARTER_ID &&
                            starterProgress.active
                        ) starterProgress.percent else row.progressPercent
                        LinearProgressIndicator(
                            progress = { percent / 100f },
                            color = palette.onCard,
                            trackColor = palette.hairline,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("library_file_${file.id}_progress")
                        )
                        Text(
                            text = "Downloading… $percent%",
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.onCardSubtext
                        )
                    }
                    else -> {
                        if (row.state == LibraryFiles.FileState.ERROR &&
                            row.errorMessage != null
                        ) {
                            Text(
                                text = row.errorMessage,
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.onCard
                            )
                        }
                        BlackPillButton(
                            text = when (row.state) {
                                LibraryFiles.FileState.UPDATE_AVAILABLE -> "Update"
                                LibraryFiles.FileState.ERROR -> "Retry"
                                else -> "Download"
                            },
                            onClick = { LibraryFiles.download(context, file) },
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                                horizontal = 20.dp,
                                vertical = 10.dp
                            ),
                            modifier = Modifier.testTag("library_file_${file.id}_button")
                        )
                    }
                }
            }
        }
    }
}
