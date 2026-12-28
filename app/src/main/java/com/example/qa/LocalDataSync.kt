package com.example.qa

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.room.withTransaction
import com.example.data.local.AppDatabase
import com.example.data.local.LocalBookEntity
import com.example.data.local.LocalDataMetaEntity
import com.example.data.local.LocalQaEntity
import com.example.data.local.clampBookCreatedAtMillis
import com.example.data.local.clampBookSizeBytes
import com.example.data.local.clampBookSizeMB
import com.example.data.local.MAX_DATA_URL_CHARS
import com.example.data.local.normalizeBookVolume
import com.example.data.local.mergeKeywordsNorm
import com.example.announcements.isValidHttpUrlWithHost
import com.example.data.local.normalizeKeywords
import com.example.data.local.stripArabicDiacritics
import com.example.data.local.SHARED_BRACKET_PAIRS
import com.example.data.local.SHARED_LABEL_SEPARATOR_CHARS
import com.example.data.local.isSharedFoldMark
import com.example.data.local.MAX_KEYWORDS
import com.example.data.local.MAX_KEYWORDS_NORM
import com.example.safeGetString
import java.io.ByteArrayInputStream
import java.io.File
// (ByteArrayOutputStream went out with the old single-shot download;
// the resumable download streams straight into its part file.)
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.zip.GZIPInputStream

// Fix 303 (local search, owner order 5 Dec 2026, spec revised 15:06 +
// language corrected 15:09): Book Finder + Ask search data lives in
// ONE versioned gzipped JSON file — Firestore's 50k/day free read quota
// is Durood-only now, so search costs zero reads and works offline.
//
// ONE file (Fix 307 / code 127, owner order 5 Dec 2026 22:09–22:11
// PKT — ALL student data in the single starter file):
//   starter — BUNDLED inside the APK as an asset
//   (assets/local-data/starter-vN.json — RAW JSON, not .gz: AAPT2
//   decompresses .gz assets at packaging): confirmed Q&As + notes +
//   EVERY non-notes book (books, sharh, past papers, guides), so the
//   app works from the first second with no first download and the
//   whole catalog is on the phone from install. The export script
//   copies the starter + the manifest into the assets folder on every
//   regeneration, so a new live file never ships a stale bundled
//   snapshot. (Before v8 there were TWO files — starter + a separate
//   books file that downloaded in the background after install. The
//   books file is gone; the starter now carries its records too, and
//   the manifest lists the starter only.)
//   Later updates arrive as a new manifest version; the phone
//   downloads the new starter (the whole file, ~2 MB gzipped).
//
// SECOND file (owner order 12 Dec 2026): durood — the 136 Durood
// Pak entries, shown inside the existing Ask section (no new
// section). It downloads after the starter, imports into the same
// local_qa table under category "Durood", and Ask works on the
// starter alone until it lands. Each file stays under 5 MB.
//
// Safety: a file is parsed + verified (SHA-256, byte count, entry
// count) BEFORE it touches Room, and the swap is one Room transaction
// — a failed or killed download leaves the old data exactly as it
// was. No Firestore, no Gemini, no auth needed here: the files are
// public, the manifest is a plain HTTP GET.
//
// Safety: a file is parsed + verified (SHA-256, byte count, entry
// count) BEFORE it touches Room, and the swap is one Room transaction
// — a failed or killed download leaves the old data exactly as it
// was. No Firestore, no Gemini, no auth needed here: the files are
// public, the manifest is a plain HTTP GET.
//
// Manifest checks (owner spec 15:06 — the 40-minute promise): the
// manifest is checked on every open (OneCroreApp cold start +
// Home entry via refresh()) AND every 30 minutes while the app is
// open (the periodic worker below), so a delta with a newly added
// book/answer reaches the user inside the promised window.
//
// RESUME RULE (owner spec 15:21): the background download must be
// resumable and must NEVER stop permanently. If the internet drops
// mid-download, the download resumes from where it stopped (HTTP
// Range + a part file in cacheDir, so even a killed app resumes
// instead of restarting) as soon as the net returns — a one-time
// WorkManager job with a CONNECTED constraint fires on reconnect,
// and the 30-minute periodic worker + every-open check keep retrying
// after that. A user's search never fails because an answer never
// arrived: the retry chain only ends when the file is verified on
// the phone.

object LocalDataSync {
    private const val TAG = "LocalDataSync"

    const val MANIFEST_URL =
        "https://raw.githubusercontent.com/DarkVeero/1-Crore-/main/local-data/manifest.json"

    const val KEY_STARTER = "starter"
    const val KEY_BOOKS = "books"
    // Durood in Ask (owner order 12 Dec 2026): the SECOND data file.
    // The starter file keeps books/Q&A/notes exactly as before; the
    // durood file (durood-vN.json.gz, far under the owner's 5 MB cap)
    // carries the 136 Durood Pak entries and imports into the same
    // local_qa table under category "Durood", so the existing Ask
    // search + answer card show them — no new section, no new table,
    // no Room migration. Ask never waits on this file: until it
    // lands, search works on the starter content alone.
    const val KEY_DUROOD = "durood"
    const val DUROOD_CATEGORY = "Durood"

    // Round 1 Area C: hard bounds for anything the manifest/server
    // hands us. The owner cap is 5 MB per data file; 16 MB leaves
    // headroom without letting a bad manifest fill the phone.
    private const val MAX_DATA_FILE_BYTES = 16 * 1024 * 1024
    private const val MAX_MANIFEST_BYTES = 256 * 1024
    private const val MAX_DECOMPRESSED_BYTES = 96 * 1024 * 1024
    private const val DOWNLOAD_DEADLINE_MILLIS = 3 * 60 * 1000L
    // Round 14 Area C (P2-3): TOTAL manifest deadline. The
    // per-read timeout alone never bounds a trickle (one byte
    // just inside every read window holds the sync forever);
    // the read loop checks this monotonic deadline and the
    // finally disconnects, falling back to "no manifest".
    internal const val MANIFEST_TOTAL_DEADLINE_MILLIS = 15_000L

    // Round 1 Area C (JSON null): JSONObject.optString turns a JSON
    // null into the TEXT "null" (yearUr/audience/volume are null on
    // thousands of starter rows), which then showed as "null \u2022 null"
    // subtitles and blocked the darja/audience fallbacks (a non-blank
    // "null" darja/audience never falls through). Every nullable field
    // is read through here: JSON null / missing -> fallback, a real
    // string/number -> its text.
    internal fun JSONObject.strOr(key: String, fallback: String = ""): String =
        if (isNull(key)) fallback else optString(key, fallback)

    internal fun JSONObject.strOrNull(key: String): String? =
        strOr(key).takeIf { it.isNotBlank() }

    // Round 36 Area C (C5): data-file URL fields are
    // bounded at import, the same 2048 cap the
    // announcement/QaConfig URLs already carry. The
    // 96 MB decompressed-file cap still let ONE row
    // carry a multi-MB bookDownloadUrl/coverUrl that
    // later reached ACTION_VIEW / Coil whole. An
    // overlong URL field drops to blank (the row
    // itself stays; a blank link hides its button) —
    // never truncated, a cut URL is a wrong URL.
    internal fun boundedDataUrl(raw: String): String {
        // Round 43 Area C: span-judged, never raw
        // length — a valid URL padded past
        // cap+1024 blanked whole. boundedTrimmedSpan
        // scans only the padding runs and copies
        // only the bounded span.
        return com.example.data.BackupCodec
            .boundedTrimmedSpan(raw, MAX_DATA_URL_CHARS)
            ?: ""
    }

    /** Bounded trimmed id, span-judged. */
    internal fun boundedImportId(raw: String): String? =
        com.example.data.BackupCodec
            .boundedTrimmedSpan(raw, MAX_IMPORT_ID_CHARS)
            ?.takeIf { it.isNotEmpty() }

    /** F15: nesting depth judged before JSONObject.
     * Round 52 Area C (fresh hunt): single-quoted
     * strings and //, /* */ and # comments hide
     * their brackets like double-quoted strings
     * do — a manifest/data file org.json parses
     * ({'a':'[[[...'} or a comment carrying
     * brackets) read depth-overflow here and
     * rejected whole, and a " inside a
     * single-quoted string opened a phantom
     * string that hid the real nesting. A quote
     * starts a string only where a key/value can
     * start (after {[(,:=; or at the start), so
     * an apostrophe inside an unquoted literal
     * (don't) never hides nesting either. */
    internal fun jsonDepthAcceptable(
        text: String,
        maxDepth: Int = 100
    ): Boolean {
        var depth = 0
        var quote: Char? = null
        var escaped = false
        var lastSignificant: Char? = null
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val activeQuote = quote
            if (activeQuote != null) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == activeQuote -> {
                        quote = null
                        lastSignificant = activeQuote
                    }
                }
                i++
                continue
            }
            when {
                // Round 53 Area C (F5): a //
                // or # comment ends at CR as
                // well as LF, like org.json.
                c == '/' && i + 1 < text.length &&
                    text[i + 1] == '/' -> {
                    while (i < text.length &&
                        text[i] != '\n' &&
                        text[i] != '\r'
                    ) i++
                }
                c == '#' -> {
                    while (i < text.length &&
                        text[i] != '\n' &&
                        text[i] != '\r'
                    ) i++
                }
                c == '/' && i + 1 < text.length &&
                    text[i + 1] == '*' -> {
                    i += 2
                    while (i + 1 < text.length &&
                        !(text[i] == '*' &&
                            text[i + 1] == '/')
                    ) i++
                    i = minOf(i + 2, text.length)
                }
                // Round 53 Area C (F16): a
                // quote after => opens a
                // string like after : or = —
                // {"a"=>"]]]"} hid no string
                // and its brackets nested.
                (c == '"' || c == '\'') &&
                    (lastSignificant == null ||
                        lastSignificant in "{[(,:=;>") -> {
                    quote = c
                    i++
                }
                c == '{' || c == '[' -> {
                    if (++depth > maxDepth) {
                        return false
                    }
                    lastSignificant = c
                    i++
                }
                c == '}' || c == ']' -> {
                    depth--
                    lastSignificant = c
                    i++
                }
                // Round 53 Area C (F5): FF is
                // org.json whitespace too.
                // Round 54 Area C (F5):
                // org.json whitespace is
                // every char <= ' '.
                c <= ' ' -> i++
                else -> {
                    lastSignificant = c
                    i++
                }
            }
        }
        return true
    }

    // Round 42 Area C (F16): ONE enum-like
    // normalisation table for import + preserved
    // rows. Mega-padded values judge by trimmed
    // span, so " Durood " / " note " cannot drop
    // to blank/default and bypass guards.
    internal fun canonicalImportType(raw: String): String {
        // Round 45 Area C: Locale.ROOT (a Turkish
        // default locale lowercased GUIDE to
        // "guıde") and separator runs collapse —
        // "past  paper" stored past__paper, a tab
        // separator stored whole, "(sharh)" stored
        // with its parentheses, all non-canonical
        // and missing every DAO type equality.
        val span = com.example.data.BackupCodec
            .boundedTrimmedSpan(
                raw, MAX_IMPORT_SHORT_FIELD_CHARS
            )?.lowercase(Locale.ROOT) ?: return "book"
        // Round 43 Area C: paper/papers/past paper
        // imported non-canonical and missed the
        // DAO type equality (past_paper) whole.
        // Round 44 Area C (F3): the shared
        // BOOK_TYPE_SYNONYMS table — sharah, حل
        // and hal imported non-canonical while
        // the query side read them as sharh/guide.
        // Round 46 Area C: strip airaab/format
        // controls BEFORE the separator replace —
        // the marks are Mn/Cf, so شَرْح stored
        // ش_رح and حَلّ stored ح_ل, non-canonical
        // and missing every DAO type equality.
        // "past papers" -> past_papers then
        // canonicalises via the shared plural
        // synonym (past_paper + s).
        val normalized = stripArabicDiacritics(span)
            .replace(Regex("[^\\p{L}\\p{N}]+"), "_")
            .trim('_')
        if (normalized.isEmpty()) return "book"
        return canonicalBookType(normalized)
            ?: normalized
    }

    internal fun canonicalImportLanguage(
        raw: String
    ): String {
        val span = com.example.data.BackupCodec
            .boundedTrimmedSpan(
                raw, MAX_IMPORT_SHORT_FIELD_CHARS
            )?.lowercase(Locale.ROOT) ?: return "ur"
        if (span.isEmpty()) return "ur"
        // Round 47 Area C: the shared
        // region-strip alias judge (QaConfig) —
        // english-us / urdu-pk / arabic-sa
        // import en/ur/ar, never the bare
        // language name. An unknown language
        // keeps its base form, as before.
        // Round 48 Area C: an unknown language
        // keeps its first token as the base
        // ("spanish (es)" -> "spanish"), the
        // same token judge the alias table uses.
        return canonicalLanguageCode(span)
            ?: span.split(Regex("[^\\p{L}\\p{N}]+"))
                .firstOrNull { it.isNotEmpty() }
            ?: span
    }

    internal fun canonicalImportAudience(
        raw: String
    ): String? {
        val span = com.example.data.BackupCodec
            .boundedTrimmedSpan(
                raw, MAX_IMPORT_SHORT_FIELD_CHARS
            )?.lowercase(Locale.ROOT) ?: return null
        if (span.isEmpty()) return null
        // Round 45/46 Area C: import judges by
        // the ONE shared stored-audience
        // canonicalisation (query parse +
        // both-forms: all/everyone/both/
        // students -> students, general ->
        // general, general/girls -> students),
        // the same judge matchesFilters applies
        // to stored rows, so import and filter
        // can never drift.
        return BookRepository
            .canonicalAudienceValue(span) ?: span
    }

    internal fun canonicalImportDarja(
        raw: String
    ): String {
        val span = com.example.data.BackupCodec
            .boundedTrimmedSpan(
                raw, MAX_IMPORT_SHORT_FIELD_CHARS
            ) ?: return ""
        // Collapse double-space + presentation
        // variants (NFKC) so equality fetch meets.
        val normalized = java.text.Normalizer
            .normalize(span, java.text.Normalizer.Form.NFKC)
        return normalized.replace(
            Regex("\\s+"), " "
        ).trim()
    }

    internal fun canonicalImportCategory(
        raw: String
    ): String =
        com.example.data.BackupCodec
            .boundedTrimmedSpan(
                raw, MAX_IMPORT_SHORT_FIELD_CHARS
            ) ?: ""

    // Round 38 Area C (NEW-6): per-field import bounds
    // for the data-file rows. Only the URL fields were
    // bounded (Round 36); ids, titles, questions,
    // answers and every short field imported whole, so
    // one row of a 96 MB decompressed file could carry
    // a multi-MB answer/title/id into Room, the scorer,
    // the renderer and the share sheet. Bounds are
    // generous against the shipped starter maxima
    // (answer <8k, title <500, bookName 123, ids <100)
    // with real headroom for growth. Policy, explicit:
    // identity/core text (id, title, question, answer,
    // name, reference/hawala) past its bound REJECTS
    // the row — the manifest count check then rejects
    // the file and the old data stays — because
    // truncating religious text or a hawala into a
    // shorter different text is never acceptable.
    // Optional fields (bookName, category, topic,
    // darja, audience, language, type, source, year,
    // label, linked id) past their bound drop WHOLE
    // to blank/default, like the URL fields; the row
    // itself stays. Nothing is ever truncated.
    internal const val MAX_IMPORT_ID_CHARS = 256
    internal const val MAX_IMPORT_TITLE_CHARS = 2_048
    internal const val MAX_IMPORT_ANSWER_CHARS = 32_768
    internal const val MAX_IMPORT_REFERENCE_CHARS = 4_096
    internal const val MAX_IMPORT_SHORT_FIELD_CHARS = 512

    // Round 39 Area C (F9): row-count precheck BEFORE
    // parsing. The count check ran after parse*Array
    // had materialized every row (entities + derived
    // norm keywords), so a manifest claiming 2,220
    // Q&As beside a 1M-row array paid the whole parse
    // before rejecting. array.length() is O(1): judge
    // it against the manifest count (when stated) and
    // an absolute per-array cap first. The cap is far
    // above the shipped arrays (qa 2,220 / notes
    // 1,553 / books 4,260 / durood 136) with growth
    // headroom; the parse functions enforce it too,
    // so no caller can materialize past it.
    internal const val MAX_IMPORT_ROWS = 100_000

    internal fun importArrayLengthAcceptable(
        array: JSONArray?,
        expectedCount: Int
    ): Boolean {
        val length = array?.length() ?: 0
        if (length > MAX_IMPORT_ROWS) return false
        return expectedCount <= 0 || length == expectedCount
    }

    // An optional trimmed field within [max] chars, or
    // "" when over. Span-judged (Round 43 Area C) so
    // a mega value is refused before trim copies it
    // and a padded-valid value still lands.
    private fun boundedOptionalField(
        raw: String,
        max: Int = MAX_IMPORT_SHORT_FIELD_CHARS
    ): String =
        // Round 43 Area C: span-judged like the
        // URL/id bounds — padded-valid kept.
        com.example.data.BackupCodec
            .boundedTrimmedSpan(raw, max) ?: ""

    // An optional enum-like field (type/source/
    // language): trimmed + lowercased within the short
    // bound, else [default] — judged before the
    // copying trim/lowercase on a mega value.
    private fun boundedEnumField(
        raw: String,
        default: String
    ): String =
        com.example.data.BackupCodec
            .boundedTrimmedSpan(
                raw, MAX_IMPORT_SHORT_FIELD_CHARS
            )?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() } ?: default

    // Bundled snapshot (File A). RAW JSON — AAPT2 decompresses .gz
    // assets at packaging, so the export script writes the raw
    // starter-vN.json into assets (see importBundledStarter). The
    // bundled manifest carries the expected entry counts, which is
    // what the asset is verified against.
    // Fix 306: the asset name is NOT hardcoded — the export writes
    // starter-v2.json for version 2, so importBundledStarter
    // derives it from the bundled manifest's version (read first).
    // AK fix 1 (28 Dec 2026): LibraryFiles bhi offline fallback
    // ke liye yehi bundled manifest parhta hai, is liye internal.
    internal const val BUNDLED_MANIFEST_ASSET = "local-data/manifest.json"

    enum class Status { NOT_STARTED, DOWNLOADING, READY, ERROR }

    private val _status = MutableStateFlow(Status.NOT_STARTED)
    val status: StateFlow<Status> = _status.asStateFlow()

    // Fix 164 (owner order 23 Dec 2026): future data updates
    // download automatically on app open with a visible top
    // progress bar — how many files, how much percent. Only
    // files that actually need downloading count; a current
    // phone shows no bar at all.
    data class DownloadProgress(
        val active: Boolean = false,
        val label: String = "",
        val filesDone: Int = 0,
        val filesTotal: Int = 0,
        val bytesDone: Long = 0L,
        val bytesTotal: Long = 0L
    ) {
        val percent: Int
            get() = if (bytesTotal <= 0L) 0
            else ((bytesDone * 100L) / bytesTotal).toInt().coerceIn(0, 100)
    }

    private val _downloadProgress = MutableStateFlow(DownloadProgress())
    val downloadProgress: StateFlow<DownloadProgress> =
        _downloadProgress.asStateFlow()
    private var progressBaseBytes = 0L

    internal fun downloadLabel(key: String): String = when (key) {
        KEY_STARTER -> "Books & answers"
        KEY_DUROOD -> "Durood"
        KEY_BOOKS -> "Books"
        else -> "Data"
    }

    // Bumped after every successful import. The repositories fold it
    // into their in-memory search-cache keys, so a fresh file never
    // serves a stale cached result.
    private val dataVersion = AtomicLong(0L)
    fun currentDataVersion(): Long = dataVersion.get()

    // Files system (25 Dec 2026): library file import bumps the
    // same counter so search caches refresh at once.
    internal fun bumpDataVersion() { dataVersion.incrementAndGet() }

    // Round 3 Area C: the SHA-256 of the last imported file per
    // key. Meta carries only the version, so a same-version
    // re-export (fixed content, version not bumped) was skipped
    // forever by syncFile's version check.
    private const val SHA_PREFS_NAME = "one_crore_local_data_sha"
    // Round 33 Area C (P3-2): a corrupt-typed stored SHA
    // reads as absent — the typed getter threw out of
    // syncFile on every sync, so the file never updated
    // again. Absent is not trusted, though: see
    // hasCorruptStoredSha256 / syncFile.
    internal fun storedSha256(context: Context, key: String): String? =
        context.applicationContext.getSharedPreferences(SHA_PREFS_NAME, Context.MODE_PRIVATE)
            .safeGetString(key, null)?.takeIf { it.isNotBlank() }

    // Round 33 Area C (P3-2): a PRESENT but unreadable
    // SHA (wrong type, or blank — rememberSha256 never
    // writes either) is corruption, not the pre-fix
    // absent seed case. syncFile must not stamp the
    // manifest SHA over it unverified (that would bless
    // whatever file is on the phone and block a
    // same-version re-export forever); it re-downloads,
    // verifies the bytes against the manifest SHA and
    // only then remembers it, overwriting the corrupt
    // value.
    internal fun hasCorruptStoredSha256(
        context: Context,
        key: String
    ): Boolean {
        val raw = context.applicationContext
            .getSharedPreferences(SHA_PREFS_NAME, Context.MODE_PRIVATE)
            .all[key] ?: return false
        return raw !is String || raw.isBlank()
    }

    internal fun rememberSha256(context: Context, key: String, sha256: String) {
        if (sha256.isBlank()) return
        context.applicationContext.getSharedPreferences(SHA_PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(key, sha256.lowercase(Locale.ROOT)).apply()
    }

    private val started = AtomicBoolean(false)
    private val syncInFlight = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    internal data class ManifestFile(
        val url: String,
        val sha256: String,
        val bytes: Int,
        val version: Int,
        val qaCount: Int = 0,
        val notesCount: Int = 0,
        val booksCount: Int = 0,
        val duroodCount: Int = 0
    )

    internal data class Manifest(
        val version: Int,
        val starter: ManifestFile?,
        val books: ManifestFile?,
        val durood: ManifestFile? = null,
        // Round 3 Area C: keys present in the manifest but
        // REJECTED by parseFile (bad URL/version/hash). Absent
        // and rejected both read as null above; only rejected
        // must queue the retry chain (see syncNow).
        val rejectedKeys: Set<String> = emptySet()
    )

    // Round 1 Area C: readiness is meta AND non-empty tables. Meta
    // alone lied after an empty/partial import (meta written, tables
    // empty) — Ask then said "Not available yet" forever instead of
    // downloading, and syncFile's version check never re-imported.
    // Round 2 Area C: per-category counts. The old totals lied two
    // ways: durood rows alone made the starter look ready with zero
    // Q&As, and notes alone (or books alone) made the catalog look
    // complete with the other half wiped. Each category the starter
    // carries must actually be present.
    suspend fun isStarterReady(db: AppDatabase): Boolean =
        runCatching {
            db.localDataMetaDao().getMeta(KEY_STARTER) != null &&
                db.localQaDao().countExcludingCategory(DUROOD_CATEGORY) > 0 &&
                db.localBookDao().countByType("notes") > 0 &&
                db.localBookDao().countNonNotes() > 0
        }.getOrElse { e ->
            // Round 4 Area C (P3): cancellation is not "not ready".
            if (e is CancellationException) throw e
            false
        }

    suspend fun isBooksReady(db: AppDatabase): Boolean =
        runCatching {
            db.localDataMetaDao().getMeta(KEY_BOOKS) != null &&
                db.localBookDao().countNonNotes() > 0
        }.getOrElse { e ->
            // Round 4 Area C (P3): cancellation is not "not ready".
            if (e is CancellationException) throw e
            false
        }

    suspend fun isDuroodReady(db: AppDatabase): Boolean =
        runCatching {
            db.localDataMetaDao().getMeta(KEY_DUROOD) != null &&
                db.localQaDao().countByCategory(DUROOD_CATEGORY) > 0
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            false
        }

    private suspend fun isFileReady(db: AppDatabase, key: String): Boolean = when (key) {
        KEY_STARTER -> isStarterReady(db)
        KEY_BOOKS -> isBooksReady(db)
        KEY_DUROOD -> isDuroodReady(db)
        else -> false
    }

    // Idempotent: safe to call from app start on every launch. The
    // first call starts the background sync; later calls are no-ops
    // (use refresh() for the every-open check).
    fun ensureStarted(context: Context) {
        if (!started.compareAndSet(false, true)) return
        refresh(context)
    }

    // A manifest re-check right now — safe to call on every open
    // (Home entry) and from the periodic worker. A no-op while a sync
    // is already running, so overlapping triggers never double the
    // download.
    fun refresh(context: Context) {
        scope.launch {
            runCatching { syncNow(context.applicationContext) }
                .onFailure { e ->
                    if (e is CancellationException) throw e
                    Log.w(TAG, "Local data sync failed", e)
                }
        }
    }

    // One full check + download pass. Never throws — every failure is
    // logged and the status goes to ERROR (when the data is still
    // incomplete), so the next trigger retries. Old data stays usable
    // throughout.
    // Round 3 Area C: returns true when everything the manifest
    // lists is on the phone (the retry worker self-chains on
    // false via Result.retry — see LocalDataSyncWorker).
    // fromRetryWorker: the worker's own backoff IS the retry
    // chain, so it must not also enqueue scheduleRetry (REPLACE
    // would cancel the running worker and loop).
    suspend fun syncNow(context: Context, fromRetryWorker: Boolean = false): Boolean {
        if (!syncInFlight.compareAndSet(false, true)) return false
        try {
            val appContext = context.applicationContext
            val db = AppDatabase.getInstance(appContext)
            _status.value = Status.DOWNLOADING
            // File A first, from the APK itself — no network needed,
            // so search works from the first second even offline.
            // A missing/corrupt asset only logs; the remote manifest
            // below can still provide the starter.
            // Round 19 Area C (P3-8): the bundled starter is
            // offered on EVERY sync, not only when the phone
            // is not ready. An APK update carrying starter
            // v13 over a ready v12 phone that stays offline
            // never imported it — the newer data sat in the
            // APK while search served v12 until the manifest
            // fetch succeeded. importBundledStarter itself
            // decides (newer-than-local, or not ready) and
            // returns before reading the asset when the
            // bundled copy is not newer.
            run {
                runCatching { importBundledStarter(appContext, db) }
                    .onFailure { e ->
                        // Round 4 Area C (P3): never swallow cancellation.
                        if (e is CancellationException) throw e
                        Log.w(TAG, "Bundled starter import failed", e)
                    }
            }
            // Fix 164: Durood is bundled in the APK too (owner
            // order 23 Dec 2026 — no download wait on first open;
            // Shahzaib's phone sat on "Durood are downloading"
            // because the file only ever arrived by download).
            runCatching { importBundledDurood(appContext, db) }
                .onFailure { e ->
                    if (e is CancellationException) throw e
                    Log.w(TAG, "Bundled durood import failed", e)
                }
            // Fix 319: backfill KEY_BOOKS for phones that imported a
            // starter before this fix (their KEY_BOOKS row is missing,
            // so Ask shows "Downloading" forever). Runs before the
            // manifest fetch, so it works even offline / when the
            // fetch fails — it only touches the local DB.
            runCatching { backfillBooksMeta(db) }
                .onFailure { e ->
                    if (e is CancellationException) throw e
                    Log.w(TAG, "Books meta backfill failed", e)
                }
            val manifest = try {
                fetchManifest()
            } catch (e: CancellationException) {
                // Round 4 Area C (P3): cancellation rethrows.
                throw e
            } catch (e: Exception) {
                // FALLBACK (owner spec 15:23 — manifest check fails):
                // the old data keeps working untouched, and the
                // reconnect job is queued so the check retries as soon
                // as the net returns (plus the 30-minute worker and
                // the next open).
                // Round 4 Area C (P2): a failed manifest check is
                // NOT complete, however ready the old data is — the
                // listed updates are unknown, so completeness cannot
                // be claimed. Before, a ready phone returned true,
                // the worker succeeded, and no retry was queued:
                // the update waited for the next open/30-min tick.
                Log.w(TAG, "Manifest fetch failed", e)
                finishStatus(db)
                _downloadProgress.value = DownloadProgress()
                if (!fromRetryWorker) {
                    runCatching { LocalDataSyncWorker.scheduleRetry(appContext) }
                        .onFailure { Log.w(TAG, "Retry schedule failed", it) }
                }
                return false
            }
            if (manifest == null) {
                // Round 4 Area C (P2): same as a failed fetch — an
                // unreadable manifest proves nothing about updates.
                finishStatus(db)
                _downloadProgress.value = DownloadProgress()
                if (!fromRetryWorker) {
                    runCatching { LocalDataSyncWorker.scheduleRetry(appContext) }
                        .onFailure { Log.w(TAG, "Retry schedule failed", it) }
                }
                return false
            }
            // Round 2 Area C: a manifest whose starter entry was
            // rejected (e.g. a non-https URL — see parseManifest)
            // must still queue the retry chain. Before, an already-
            // ready phone saw "complete" and never retried, so the
            // update silently never arrived until the next open.
            if (manifest.starter == null) {
                Log.w(TAG, "Manifest has no usable starter entry; queueing retry")
                finishStatus(db, booksRequired = manifest.books != null)
                if (!fromRetryWorker) {
                    runCatching { LocalDataSyncWorker.scheduleRetry(appContext) }
                        .onFailure { Log.w(TAG, "Retry schedule failed", it) }
                }
                // Books/durood entries may still be usable below.
            }
            // FALLBACK (owner spec 15:23): drop part files that belong
            // to no current manifest entry (old version / old sha) —
            // but NEVER the parts of the two files this pass is about
            // to download, so a half-finished starter part survives
            // while the books file downloads.
            cleanStaleParts(
                appContext,
                listOfNotNull(
                    manifest.starter?.let { partFileFor(appContext, KEY_STARTER, it) },
                    manifest.books?.let { partFileFor(appContext, KEY_BOOKS, it) },
                    manifest.durood?.let { partFileFor(appContext, KEY_DUROOD, it) }
                )
            )
            // Staged, in order: starter first (search works at once),
            // then the full catalog right after, still in the background.
            // Since v8 the manifest lists the starter only (it carries
            // the whole catalog) — the books line below is a no-op
            // when the manifest has no books entry.
            // Round 4 Area C (P2): capture each listed file's
            // outcome. Completeness below requires every listed
            // update to have LANDED — readiness of the OLD version
            // used to claim complete when the new download failed,
            // so the worker succeeded and no retry was queued.
            // Fix 164: progress bar counts only files that
            // will really download this pass.
            run {
                // Files system (25 Dec 2026): sirf durood auto
                // download hota hai; starter/books Files list se
                // user ke dabane par aate hain.
                val needed = listOfNotNull(
                    manifest.durood?.let { KEY_DUROOD to it }
                ).filter { (key, file) ->
                    val local = db.localDataMetaDao().getMeta(key)
                    !(local != null && local.version >= file.version &&
                        isFileReady(db, key) &&
                        storedSha256(appContext, key) ==
                        file.sha256.lowercase(Locale.ROOT))
                }
                progressBaseBytes = 0L
                _downloadProgress.value = if (needed.isEmpty()) {
                    DownloadProgress()
                } else {
                    DownloadProgress(
                        active = true,
                        label = downloadLabel(needed.first().first),
                        filesDone = 0,
                        filesTotal = needed.size,
                        bytesDone = 0L,
                        bytesTotal = needed.sumOf { it.second.bytes.toLong() }
                    )
                }
            }
            // Files system (25 Dec 2026): starter update auto
            // download nahi hota — Files list mein UPDATE dikhta
            // hai, user dabaye to downloadStarterManually chalta
            // hai. Bundled starter pehle hi import ho chuka hai,
            // is liye readiness hi completeness hai.
            val starterLanded = isStarterReady(db)
            val booksLanded = true
            // Durood second file last (owner order 12 Dec 2026): Ask
            // already works on the starter alone, so this download
            // never blocks a search — the durood entries simply join
            // the results once the file lands, and the resumable
            // download + retry chain keep trying until it does.
            val duroodLanded = manifest.durood?.let { file ->
                syncFile(appContext, db, KEY_DUROOD, file)
            } ?: true
            val booksRequired = false
            finishStatus(db, booksRequired)
            // Round 3 Area C: a REJECTED books/durood entry (bad
            // URL/version/hash in the manifest) queues the retry
            // chain exactly like a rejected starter — before, an
            // already-ready phone saw "complete" and the rejected
            // update silently never arrived.
            // Round 4 Area C (P2): complete only when every listed
            // update landed (starter/books/durood syncFile true),
            // not merely when the previous version is readable.
            val complete = isSyncComplete(
                hasStarterEntry = manifest.starter != null,
                rejectedKeysEmpty = manifest.rejectedKeys.isEmpty(),
                starterLanded = starterLanded,
                booksLanded = booksLanded,
                duroodLanded = duroodLanded,
                starterReady = isStarterReady(db),
                booksRequired = booksRequired,
                booksReady = isBooksReady(db),
                duroodRequired = manifest.durood != null,
                duroodReady = isDuroodReady(db)
            )
            if (!fromRetryWorker) {
                if (!complete) {
                    runCatching { LocalDataSyncWorker.scheduleRetry(appContext) }
                        .onFailure { Log.w(TAG, "Retry schedule failed", it) }
                } else {
                    scheduleRetryIfIncomplete(
                        appContext, db, booksRequired,
                        duroodRequired = manifest.durood != null
                    )
                }
            }
            _downloadProgress.value = DownloadProgress()
            // Files system: nayi file/update par notification.
            runCatching { LibraryFiles.checkAndNotify(appContext) }
            return complete
        } finally {
            syncInFlight.set(false)
        }
    }

    // RESUME RULE (owner spec 15:21): a failed or half-finished
    // download is NEVER the end of the story. If any file is still
    // missing, a one-time job with a CONNECTED constraint is queued —
    // WorkManager fires it the moment the net returns, and the
    // download resumes from its part file instead of restarting. The
    // 30-minute periodic worker + every-open check are the backstop,
    // so the retry chain only ends when the file is verified on the
    // phone. KEEP means one pending retry is enough — a second
    // failure while one is already queued does not stack another.
    private suspend fun scheduleRetryIfIncomplete(
        context: Context,
        db: AppDatabase,
        booksRequired: Boolean = true,
        // Durood file: retry until it lands, but only when the
        // manifest actually lists it — otherwise a manifest without
        // a durood entry would queue the retry job forever.
        duroodRequired: Boolean = false
    ) {
        if (isStarterReady(db) &&
            (!booksRequired || isBooksReady(db)) &&
            (!duroodRequired || isDuroodReady(db))
        ) return
        runCatching {
            LocalDataSyncWorker.scheduleRetry(context)
        }.onFailure { Log.w(TAG, "Retry schedule failed", it) }
    }

    // Fix 319 (8 Dec 2026 — owner: "Downloading, please wait."
    // never leaves Ask): since Fix 307 / code 127 the starter
    // carries the whole catalog and the manifest lists no separate
    // books file, so importBooksData never runs and KEY_BOOKS is
    // never written — yet QaRepository/BookRepository gate their
    // "downloading" flag on isBooksReady() = KEY_BOOKS meta
    // exists. On any phone whose DB was (re)created after v8
    // (fresh install, app-data clear, bundled-starter rebuild)
    // the flag is false forever and every search shows the
    // downloading line even though the starter is fully
    // downloaded and searchable. The starter import now writes
    // KEY_BOOKS too; this backfills phones that already imported
    // one, from the starter meta's version — no re-download,
    // no network needed, idempotent (no-op once the row exists).
    private suspend fun backfillBooksMeta(db: AppDatabase) {
        val starter = db.localDataMetaDao().getMeta(KEY_STARTER) ?: return
        if (db.localBookDao().count() == 0) return
        if (db.localDataMetaDao().getMeta(KEY_BOOKS) != null) return
        db.localDataMetaDao().upsert(
            LocalDataMetaEntity(
                KEY_BOOKS,
                starter.version,
                System.currentTimeMillis(),
                db.localBookDao().count()
            )
        )
        Log.i(TAG, "Backfilled KEY_BOOKS meta from starter v${starter.version}")
    }

    // READY only when the starter is on the phone (and, on manifests
    // that still list a separate books file, when the books file is
    // on the phone too); otherwise ERROR — the next trigger retries.
    // (The dialog does not read this; it reads the per-file
    // readiness from the search outcomes.) Since v8 the manifest has
    // no books entry, so booksRequired is false and the starter
    // alone means READY — otherwise a v8 phone would queue a retry
    // forever for a file that no longer exists.
    private suspend fun finishStatus(db: AppDatabase, booksRequired: Boolean = true) {
        _status.value =
            if (isStarterReady(db) && (!booksRequired || isBooksReady(db))) Status.READY else Status.ERROR
    }

    // The bundled File A: read the asset, verify it, then import
    // through the same path as a download. Offered on every sync;
    // imports when no starter is ready yet, or when the bundled
    // version is newer than the ready local one (Round 19 P3-8).
    // NOTE (verified on the code-124 APK): the asset is RAW JSON
    // (starter-v1.json), NOT the .gz — AAPT2 decompresses .gz assets
    // at packaging time, so the file lands in the APK as raw JSON
    // (7,714,370 bytes, deflate-compressed to ~1.9 MB inside the APK
    // — the same total size). The code reads it directly, no gunzip.
    // Verification here is parse + entry counts against the bundled
    // manifest (no SHA-256: the manifest's hash is for the .gz bytes
    // of the download, and the APK signature itself guarantees the
    // asset's integrity).
    // Round 10 Area C (P3-6): the descriptor for the v1-asset
    // fallback — actual version 1, blank SHA (never remembered),
    // zero counts (unknown for v1; importStarterData's own
    // empty/duplicate/category guards still apply).
    internal fun bundledFallbackFile(file: ManifestFile): ManifestFile =
        file.copy(
            version = 1,
            sha256 = "",
            bytes = 0,
            qaCount = 0,
            notesCount = 0,
            booksCount = 0,
            duroodCount = 0
        )

    /**
     * Round 19 Area C (P3-8): import the bundled starter
     * when the phone is not ready (fresh install / wiped
     * tables — old data beats no data, whatever its
     * version), or when the bundled version is NEWER than
     * the ready local one (APK update, still offline).
     * Same-or-older over a ready phone never imports: a
     * same-version bundled copy must not overwrite a
     * same-version remote re-export the phone downloaded.
     */
    internal fun shouldImportBundledStarter(
        localVersion: Int?,
        starterReady: Boolean,
        bundledVersion: Int
    ): Boolean =
        !starterReady || localVersion == null ||
            bundledVersion > localVersion

    private suspend fun importBundledStarter(context: Context, db: AppDatabase) {
        val manifestText = context.assets.open(BUNDLED_MANIFEST_ASSET)
            .bufferedReader(Charsets.UTF_8).readText()
        val manifest = parseManifest(manifestText) ?: run {
            Log.w(TAG, "Bundled manifest unreadable")
            return
        }
        val file = manifest.starter ?: run {
            Log.w(TAG, "Bundled manifest has no starter file")
            return
        }
        // Round 19 Area C (P3-8): decide from the small
        // bundled manifest + local meta BEFORE reading the
        // multi-MB asset, so the every-sync offer above
        // costs nothing on a current phone.
        val localVersion = db.localDataMetaDao()
            .getMeta(KEY_STARTER)?.version
        val starterReady = isStarterReady(db)
        if (!shouldImportBundledStarter(
                localVersion, starterReady, file.version
            )
        ) {
            return
        }
        // Fix 306: the asset name carries the version — derive it
        // from the bundled manifest, so the v2 export's
        // starter-v2.json loads (and future bumps never break a
        // fresh install). Fall back to v1 only if the asset for
        // this version is somehow missing (a stale asset folder).
        val starterAsset = "local-data/starter-v${file.version}.json"
        var fellBackToV1 = false
        val jsonText = try {
            context.assets.open(starterAsset)
        } catch (e: Exception) {
            if (file.version == 1) throw e
            Log.w(TAG, "Bundled starter v${file.version} missing, falling back to v1")
            fellBackToV1 = true
            context.assets.open("local-data/starter-v1.json")
        }.bufferedReader(Charsets.UTF_8).readText()
        // Round 10 Area C (P3-6): v1 CONTENT must be stamped as
        // v1. The fallback used to import it under the newer
        // manifest file — meta version AND remembered SHA-256
        // claimed the new version, so syncFile saw the phone as
        // current and the real update never downloaded. The
        // fallback descriptor carries the actual version, no
        // SHA, and no counts (the newer counts describe the
        // missing file, not v1 — the empty/duplicate guards in
        // importStarterData still verify the content itself).
        val effectiveFile = if (fellBackToV1) {
            bundledFallbackFile(file)
        } else {
            file
        }
        // Round 19 Area C (P3-8): the v1 fallback must never
        // downgrade a READY phone — the decision above was
        // made on the manifest's newer version, but the
        // asset actually present is v1.
        if (fellBackToV1 && starterReady &&
            localVersion != null &&
            effectiveFile.version <= localVersion
        ) {
            Log.w(
                TAG,
                "Bundled starter fell back to v1; keeping " +
                    "ready local v$localVersion"
            )
            return
        }
        val imported = importStarterData(
            db, jsonText, effectiveFile,
            allowZeroCounts = fellBackToV1
        )
        if (imported) {
            if (!fellBackToV1) {
                rememberSha256(context, KEY_STARTER, file.sha256)
            }
            dataVersion.incrementAndGet()
            Log.i(TAG, "Bundled starter v${effectiveFile.version} imported")
        }
    }

    // Fix 164: bundled Durood, same decide-before-read rule
    // as the bundled starter — import when not ready or when
    // the bundled version is newer than the local one.
    private suspend fun importBundledDurood(context: Context, db: AppDatabase) {
        val manifestText = context.assets.open(BUNDLED_MANIFEST_ASSET)
            .bufferedReader(Charsets.UTF_8).readText()
        val manifest = parseManifest(manifestText) ?: return
        val file = manifest.durood ?: return
        val localVersion = db.localDataMetaDao()
            .getMeta(KEY_DUROOD)?.version
        val ready = isDuroodReady(db)
        if (ready && localVersion != null &&
            file.version <= localVersion
        ) return
        val jsonText = context.assets
            .open("local-data/durood-v${file.version}.json")
            .bufferedReader(Charsets.UTF_8).readText()
        if (importDuroodData(db, jsonText, file)) {
            rememberSha256(context, KEY_DUROOD, file.sha256)
            dataVersion.incrementAndGet()
            Log.i(TAG, "Bundled durood v${file.version} imported")
        }
    }

    // Downloads + verifies + imports ONE file when its version is
    // newer than the one on the phone. Returns false on any failure
    // (the old data stays — nothing is written before verification).
    // A failure here does NOT end the retry chain: syncNow queues the
    // reconnect job (see scheduleRetryIfIncomplete), so the next
    // attempt resumes from the part file instead of restarting.
    // Round 4 Area C (P2): completeness = every listed update
    // landed AND the data is readable. Readiness alone (the old
    // version still works) never counts as complete.
    internal fun isSyncComplete(
        hasStarterEntry: Boolean,
        rejectedKeysEmpty: Boolean,
        starterLanded: Boolean,
        booksLanded: Boolean,
        duroodLanded: Boolean,
        starterReady: Boolean,
        booksRequired: Boolean,
        booksReady: Boolean,
        duroodRequired: Boolean,
        duroodReady: Boolean
    ): Boolean = hasStarterEntry && rejectedKeysEmpty &&
        starterLanded && booksLanded && duroodLanded &&
        starterReady &&
        (!booksRequired || booksReady) &&
        (!duroodRequired || duroodReady)

    // Round 4 Area C (P2): see the downgrade guard in syncFile.
    internal fun isDowngradeBlocked(
        localVersion: Int?,
        fileVersion: Int,
        fileReady: Boolean
    ): Boolean = localVersion != null && fileVersion < localVersion && fileReady

    private suspend fun syncFile(
        context: Context,
        db: AppDatabase,
        key: String,
        file: ManifestFile
    ): Boolean {
        return try {
            val local = db.localDataMetaDao().getMeta(key)
            // Round 1 Area C: a current version with empty tables is
            // NOT done — fall through and re-download/re-import.
            // Round 3 Area C: same version but a CHANGED sha is a
            // re-export — re-import it. A missing stored sha
            // (imported before this fix) seeds from the manifest
            // so the NEXT change is caught.
            if (local != null && local.version >= file.version && isFileReady(db, key)) {
                // Round 4 Area C (P2): downgrade guard. A manifest
                // listing an OLDER version than the phone (rolled-
                // back manifest, stale mirror) must never replace
                // newer data — the sha-difference re-import below
                // did exactly that and downgraded the meta too.
                // The phone is ahead: that counts as landed. (A
                // same-version sha change still re-imports, and a
                // not-ready phone still restores from the listed
                // file below — old data beats no data.)
                if (isDowngradeBlocked(local.version, file.version, fileReady = true)) {
                    Log.i(TAG, "File $key manifest v${file.version} older than local v${local.version}; keeping local")
                    return true
                }
                val storedSha = storedSha256(context, key)
                // Round 66 Area C (P2): KEY_BOOKS meta can come
                // from the starter import/backfill, which never
                // imported a separate books file and stored no
                // books SHA. Seeding the manifest SHA there
                // marked a same-version separate books file as
                // landed forever. For books, a missing SHA must
                // download + verify once; rememberSha256 after
                // import then makes later syncs no-ops.
                if (storedSha == null && key != KEY_BOOKS &&
                    !hasCorruptStoredSha256(context, key)
                ) {
                    rememberSha256(context, key, file.sha256)
                    return true
                }
                if (storedSha == file.sha256.lowercase(Locale.ROOT)) return true
                // Round 33 Area C (P3-2): a corrupt stored
                // SHA lands here too — fall through to the
                // download + byte-level SHA verify below
                // instead of stamping the manifest SHA over
                // an unverified local file.
                Log.i(TAG, "File $key sha changed at v${file.version}; re-importing")
            }
            val gzBytes = downloadResumable(context, key, file) ?: return false
            if (gzBytes.size != file.bytes) {
                Log.w(TAG, "File $key size mismatch: ${gzBytes.size} != ${file.bytes}")
                return false
            }
            if (sha256Hex(gzBytes) != file.sha256.lowercase(Locale.ROOT)) {
                Log.w(TAG, "File $key SHA-256 mismatch")
                return false
            }
            val jsonText = gunzipToString(gzBytes)
            val imported = when (key) {
                KEY_STARTER -> importStarterData(db, jsonText, file)
                KEY_BOOKS -> importBooksData(db, jsonText, file)
                KEY_DUROOD -> importDuroodData(db, jsonText, file)
                else -> false
            }
            val curProgress = _downloadProgress.value
            if (curProgress.active) {
                progressBaseBytes += file.bytes.toLong()
                _downloadProgress.value = curProgress.copy(
                    filesDone = (curProgress.filesDone + 1)
                        .coerceAtMost(curProgress.filesTotal),
                    bytesDone = progressBaseBytes
                        .coerceAtMost(curProgress.bytesTotal)
                )
            }
            if (imported) {
                rememberSha256(context, key, file.sha256)
                dataVersion.incrementAndGet()
                Log.i(TAG, "File $key v${file.version} imported")
            } else {
                // FALLBACK (owner spec 15:23 — corrupt delta): the
                // file parsed/verified wrong, so the part is dropped
                // and the next trigger re-downloads it fresh. The old
                // data was never touched — it keeps working.
                runCatching { partFileFor(context, key, file).delete() }
            }
            imported
        } catch (e: CancellationException) {
            // Round 4 Area C (P3): cancellation is not a sync failure.
            throw e
        } catch (e: StackOverflowError) {
            Log.w(TAG, "File $key sync failed: nesting", e)
            false
        } catch (e: Exception) {
            Log.w(TAG, "File $key sync failed", e)
            false
        }
    }

    // Files system (25 Dec 2026): starter sirf user ke dabane
    // par download hota hai (Files list). Progress callback UI ko
    // % deta hai; verify + transaction syncFile ke andar hi hai,
    // fail ho to purana data waisa hi chalta hai.
    internal suspend fun downloadStarterManually(
        context: Context,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): Boolean {
        val appContext = context.applicationContext
        val manifest = fetchManifest() ?: return false
        val file = manifest.starter ?: return false
        val db = AppDatabase.getInstance(appContext)
        progressBaseBytes = 0L
        _downloadProgress.value = DownloadProgress(
            active = true,
            label = downloadLabel(KEY_STARTER),
            filesDone = 0,
            filesTotal = 1,
            bytesDone = 0L,
            bytesTotal = file.bytes.toLong()
        )
        return try {
            val ok = syncFile(appContext, db, KEY_STARTER, file)
            val progress = _downloadProgress.value
            onProgress(
                if (ok) file.bytes.toLong() else progress.bytesDone,
                file.bytes.toLong()
            )
            ok
        } finally {
            _downloadProgress.value = DownloadProgress()
        }
    }

    // The starter holds the Q&As + the notes + EVERY non-notes book
    // (Fix 307 / code 127, owner order 5 Dec 2026 22:09–22:11 PKT:
    // ALL student data in the single starter file — no separate
    // books file anymore). The notes merge keeps every non-notes book
    // already on the phone, and the books merge keeps the notes — a
    // starter import must NEVER wipe either side. The books array is
    // optional: older starters (v7 and before) carry no "books" and
    // their manifest has booksCount 0, so they still import.
    internal suspend fun importStarterData(
        db: AppDatabase,
        jsonText: String,
        file: ManifestFile,
        allowZeroCounts: Boolean = false
    ): Boolean {
        // F15: deeply nested JSON must reject, not
        // crash (StackOverflowError is not Exception).
        // (Root parse below is guarded by caller
        // syncFile catch; see parse guard there.)
        // Round 42 Area C (F4): zero manifest counts
        // reject for starter (a 1-row file replaced
        // 2,220). Only the bundled v1 asset fallback
        // (trusted APK content, counts unknown)
        // passes allowZeroCounts.
        if (!allowZeroCounts &&
            (file.qaCount <= 0 || file.notesCount <= 0 ||
                file.booksCount <= 0)
        ) {
            Log.w(TAG, "Starter import rejected: zero counts")
            return false
        }
        if (!jsonDepthAcceptable(jsonText)) return false
        val root = JSONObject(jsonText)
        // Round 39 Area C (F9): length precheck before
        // any row materializes (see MAX_IMPORT_ROWS).
        if (!importArrayLengthAcceptable(
                root.optJSONArray("qa"), file.qaCount
            ) || !importArrayLengthAcceptable(
                root.optJSONArray("notes"), file.notesCount
            ) || !importArrayLengthAcceptable(
                root.optJSONArray("books"), file.booksCount
            )
        ) {
            Log.w(TAG, "Starter import rejected: array length precheck")
            return false
        }
        val qa = parseQaArray(root.optJSONArray("qa"))
        val notes = parseBookArray(root.optJSONArray("notes"))
        val books = parseBookArray(root.optJSONArray("books"))
        if (file.qaCount > 0 && qa.size != file.qaCount) {
            Log.w(TAG, "Starter QA count mismatch: ${qa.size} != ${file.qaCount}")
            return false
        }
        if (file.notesCount > 0 && notes.size != file.notesCount) {
            Log.w(TAG, "Starter notes count mismatch: ${notes.size} != ${file.notesCount}")
            return false
        }
        if (file.booksCount > 0 && books.size != file.booksCount) {
            Log.w(TAG, "Starter books count mismatch: ${books.size} != ${file.booksCount}")
            return false
        }
        // Round 1 Area C: never swap good data for an empty/blank/
        // duplicate file, even when the manifest carries no counts
        // (count checks above pass vacuously at 0). Duplicate ids
        // would silently collapse in Room's REPLACE insert, so the
        // table would hold fewer rows than the file claims.
        if (qa.isEmpty() || (notes.isEmpty() && books.isEmpty())) {
            Log.w(TAG, "Starter import rejected: empty qa=${qa.size} notes=${notes.size} books=${books.size}")
            return false
        }
        // Round 3 Area C: mismatched rows reject the file. A
        // starter Q&A claiming the durood category would be
        // preserved/replaced as a durood row; a notes-array row
        // typed as a book (or a books-array row typed notes)
        // breaks the merge + readiness counts the same way.
        // Round 35 Area C (F1): trimmed, like the DAO —
        // a padded " Durood " starter row slipped past.
        if (qa.any { it.category.trim().equals(DUROOD_CATEGORY, ignoreCase = true) } ||
            notes.any { it.type != "notes" } ||
            books.any { it.type == "notes" }
        ) {
            Log.w(TAG, "Starter import rejected: category/type mismatch")
            return false
        }
        // Round 3 Area C: empty-category consistency with
        // isStarterReady (qa + notes + non-notes all present).
        // An import that leaves a category empty on a phone with
        // none already must not bump meta — before, meta bumped,
        // readiness stayed false, and every sync re-downloaded
        // the same file. A category already on the phone is
        // preserved by the merges, so that import may proceed.
        if (notes.isEmpty() && db.localBookDao().countByType("notes") == 0) {
            Log.w(TAG, "Starter import rejected: no notes in file or on phone")
            return false
        }
        if (books.isEmpty() && db.localBookDao().countNonNotes() == 0) {
            Log.w(TAG, "Starter import rejected: no books in file or on phone")
            return false
        }
        if (qa.distinctBy { it.id }.size != qa.size ||
            (notes + books).distinctBy { it.id }.size != notes.size + books.size
        ) {
            Log.w(TAG, "Starter import rejected: duplicate ids")
            return false
        }
        // FALLBACK (owner spec 15:23 — corrupt delta): the whole
        // import is ONE transaction — QA replace + notes merge +
        // books merge + meta upsert either all land or none do. A
        // crash or a DB error mid-import leaves the PREVIOUS good
        // data exactly as it was (the meta version stays old, so the
        // next trigger re-downloads and retries the import).
        // Round 2 Area C: cross-file id collision guard. Starter Q&A
        // and durood rows share local_qa and its REPLACE insert — a
        // starter id equal to a durood id would silently overwrite
        // one with the other. Reject the file; old data stays.
        val existingDuroodRows = db.localQaDao().getByCategory(DUROOD_CATEGORY)
        if (hasIdCollision(qa.map { it.id }, existingDuroodRows.map { it.id })) {
            Log.w(TAG, "Starter import rejected: QA id collides with a durood id")
            return false
        }
        // Round 32 Area C (P3-4): books/notes cross-side
        // collision guard, both directions. The merges
        // replaceAll(existingOtherSide + incoming) on one
        // table with REPLACE inserts, so an incoming
        // notes id equal to a stored BOOK id (or an
        // incoming books id equal to a stored NOTES id)
        // silently destroyed the stored row of the other
        // side — the side this file does not replace.
        // Reject the file like the durood/QA guard above;
        // the previous good catalog stays whole.
        val existingNotes = db.localBookDao().getByType("notes")
        val existingNonNotes = db.localBookDao().getNonNotes()
        if (hasIdCollision(notes.map { it.id }, existingNonNotes.map { it.id }) ||
            hasIdCollision(books.map { it.id }, existingNotes.map { it.id })
        ) {
            Log.w(TAG, "Starter import rejected: books/notes id collides with the other side")
            return false
        }
        db.withTransaction {
            // Durood in Ask (owner order 12 Dec 2026): the durood
            // rows live in this same table (category "Durood") but
            // come from the second file — a starter update must
            // NEVER wipe them, so they are read back and re-inserted
            // with the fresh Q&As, exactly like the notes/books merge.
            val duroodRows = db.localQaDao().getByCategory(DUROOD_CATEGORY)
            // Files system (25 Dec 2026): user ki download ki hui
            // library files ke rows bhi preserve — starter update
            // unhein kabhi na uraye.
            val libraryRows = db.localQaDao()
                .getIdsByIdPrefix(LibraryFiles.ID_PREFIX)
                .mapNotNull { db.localQaDao().getById(it) }
            // Round 36 Area C (C1): preserved rows are
            // canonicalized before reinsert — the raw
            // entity bypassed fromQaEntry's trim, so a
            // padded " Durood " / "\tDurood\n" category
            // was re-stored padded forever (and, with
            // space-only SQLite TRIM, could be missed
            // by this very read and wiped).
            db.localQaDao().replaceAll(
                qa + canonicalPreservedQaRows(duroodRows) + libraryRows
            )
            // Round 2 Area C: empty-notes guard, like books below —
            // mergeNotes with an empty list wiped every note on the
            // phone when a starter carried books but no notes array.
            if (notes.isNotEmpty()) mergeNotes(db, notes)
            if (books.isNotEmpty()) mergeBooks(db, books)
            db.localDataMetaDao().upsert(
                LocalDataMetaEntity(KEY_STARTER, file.version, System.currentTimeMillis(), qa.size + notes.size + books.size)
            )
            // Fix 319 (8 Dec 2026): since Fix 307 / code 127 the
            // starter carries the whole catalog (qa + notes + books)
            // and the manifest lists no separate books file, so
            // importBooksData never runs. Record here that the books
            // arrived with the starter — otherwise isBooksReady()
            // stays false forever and Ask shows "Downloading, please
            // wait." on every search (QaRepository + BookRepository
            // both gate their downloading flag on it).
            // Round 3 Area C: never bump KEY_BOOKS meta for an
            // empty books category (meta said current while
            // isBooksReady's count said otherwise).
            if (books.isNotEmpty() || db.localBookDao().countNonNotes() > 0) {
                db.localDataMetaDao().upsert(
                    LocalDataMetaEntity(
                        KEY_BOOKS, file.version, System.currentTimeMillis(),
                        if (books.isNotEmpty()) books.size else db.localBookDao().countNonNotes()
                    )
                )
            }
        }
        return true
    }

    // The books file holds every non-notes book. The merge keeps the
    // starter's notes and swaps the rest — replacing the whole table
    // here would delete the notes.
    private suspend fun importBooksData(
        db: AppDatabase,
        jsonText: String,
        file: ManifestFile
    ): Boolean {
        if (!jsonDepthAcceptable(jsonText)) return false
        val root = JSONObject(jsonText)
        if (!importArrayLengthAcceptable(
                root.optJSONArray("books"), file.booksCount
            )
        ) {
            Log.w(TAG, "Books import rejected: array length precheck")
            return false
        }
        val books = parseBookArray(root.optJSONArray("books"))
        if (file.booksCount > 0 && books.size != file.booksCount) {
            Log.w(TAG, "Books count mismatch: ${books.size} != ${file.booksCount}")
            return false
        }
        if (books.isEmpty() || books.distinctBy { it.id }.size != books.size) {
            Log.w(TAG, "Books import rejected: empty or duplicate ids (${books.size})")
            return false
        }
        // Round 3 Area C: a notes-typed row in the books file
        // would survive mergeBooks as a "note" and break the
        // catalog counts — reject like the starter side.
        if (books.any { it.type == "notes" }) {
            Log.w(TAG, "Books import rejected: notes-typed row")
            return false
        }
        // Round 32 Area C (P3-4): an incoming book id
        // equal to a stored NOTES id would REPLACE-
        // destroy that note in mergeBooks (the notes are
        // the side this file preserves). Reject the
        // file, exactly like the starter guard.
        val existingNotes = db.localBookDao().getByType("notes")
        if (hasIdCollision(books.map { it.id }, existingNotes.map { it.id })) {
            Log.w(TAG, "Books import rejected: book id collides with a notes id")
            return false
        }
        // FALLBACK (owner spec 15:23 — corrupt delta): one
        // transaction, same as the starter — all or nothing, the
        // previous good catalog survives any failure mid-import.
        db.withTransaction {
            mergeBooks(db, books)
            db.localDataMetaDao().upsert(
                LocalDataMetaEntity(KEY_BOOKS, file.version, System.currentTimeMillis(), books.size)
            )
        }
        return true
    }

    // Durood in Ask (owner order 12 Dec 2026): the second file holds
    // the 136 Durood Pak entries (name, Arabic text with airaab,
    // fazilat, riwayat, hawala — triple-verified from the posters).
    // They import into the SAME local_qa table under category
    // "Durood", shaped as ordinary Ask entries — title/question =
    // the durood's name, answer = Arabic text + fazilat + riwayat,
    // reference = the hawala — so the existing Ask search and answer
    // card show them with no new section and no UI change. Only the
    // durood category is swapped; the starter Q&As are never touched.
    // One transaction, same as the starter — all or nothing.
    internal suspend fun importDuroodData(
        db: AppDatabase,
        jsonText: String,
        file: ManifestFile,
        allowZeroCounts: Boolean = false
    ): Boolean {
        if (!allowZeroCounts && file.duroodCount <= 0) {
            return false
        }
        if (!jsonDepthAcceptable(jsonText)) return false
        val root = JSONObject(jsonText)
        if (!importArrayLengthAcceptable(
                root.optJSONArray("durood"), file.duroodCount
            )
        ) {
            Log.w(TAG, "Durood import rejected: array length precheck")
            return false
        }
        val durood = parseDuroodArray(root.optJSONArray("durood"))
        if (file.duroodCount > 0 && durood.size != file.duroodCount) {
            Log.w(TAG, "Durood count mismatch: ${durood.size} != ${file.duroodCount}")
            return false
        }
        if (durood.isEmpty() || durood.distinctBy { it.id }.size != durood.size) return false
        // Round 2 Area C: cross-file id collision guard (twin of the
        // starter side) — a durood id equal to a starter Q&A id
        // would REPLACE-overwrite that Q&A, and the next durood
        // delete-by-category would take it with it. Reject the file.
        val existingQaIds = db.localQaDao().getByCategory(DUROOD_CATEGORY)
            .map { canonicalIdTrim(it.id) }.toSet()
        // Round 66 Area C (P3): trimmed compare via
        // hasIdCollision — exact getById missed a legacy
        // padded starter id " x ", the durood row landed,
        // and every later starter update then rejected on
        // the starter-side trimmed guard forever.
        val candidateIds = durood.map { it.id }
            .filter { canonicalIdTrim(it) !in existingQaIds }
        if (hasIdCollision(
                candidateIds,
                db.localQaDao().getIdsExcludingCategory(DUROOD_CATEGORY)
            )
        ) {
            Log.w(TAG, "Durood import rejected: id collides with a starter QA id")
            return false
        }
        db.withTransaction {
            db.localQaDao().deleteByCategory(DUROOD_CATEGORY)
            db.localQaDao().insertAll(durood)
            db.localDataMetaDao().upsert(
                LocalDataMetaEntity(KEY_DUROOD, file.version, System.currentTimeMillis(), durood.size)
            )
        }
        return true
    }

    // Round 44 Area C (F8): the hawala label and
    // its value are span-judged separately. The
    // cap+16 allowance meant "حوالہ:" plus more
    // than 9 spaces before a max-length hawala
    // dropped the whole durood row though the
    // trimmed value was exactly at cap. The label
    // (with any spacing around its colon) is
    // recognised in place — no copy of a mega raw
    // — and only the value span is judged against
    // MAX_IMPORT_REFERENCE_CHARS. Null = value
    // over cap (row rejects, never truncated).
    internal fun boundedHawalaReference(
        raw: String
    ): String? {
        // Round 45 Area C: label variants — a
        // vocalised حَوَالَہ:, a colon-less
        // "حوالہ <value>", and NBSP/ZWNJ spacing
        // around the colon were unrecognised.
        // Round 46 Area C: precise label grammar,
        // bounded per label (256 chars of letters/
        // marks/format controls — the old 32-char
        // scan rejected a max-length hawala whose
        // label carried >32 marks, and a U+200B
        // inside the label broke it whole):
        //   [ ( ] حوالہ [ جات ] separator value [ ) ]
        // separator = : ： ﹕ ۔ . - – — or spacing
        // (colon-less). حوالہ جات: strips whole
        // (the old strip stranded "جات: value");
        // (حوالہ: value), حوالہ۔ value and
        // حوالہ - value strip; a repeated label
        // (حوالہ: حوالہ: value) strips both.
        // Content is never eaten: حوالہ کی کتاب
        // (possessive phrase) and حوالہ جات کی
        // کتاب keep whole, a glued حوالہجات with
        // no separator is content.
        // Round 47 Area C: bracket grammar is
        // complete — [حوالہ: value] and doubled
        // ((حوالہ: value)) strip with MATCHING
        // closers (a mismatched closer is value
        // content), حوالہ؛ value (Arabic
        // semicolon, and ; / fullwidth) is a
        // separator, and the repeated-label bound
        // rises 3 -> 8: four labels before a
        // max-length value rejected the row
        // whole. The bound stays honest — each
        // label is still 256-bounded and bracket
        // nesting caps at 8 per label; past that
        // the text is content, judged by the
        // value cap like any other hawala.
        fun isSpacing(c: Char): Boolean =
            c.isWhitespace() || c.code == 0x00A0 ||
                Character.getType(c) ==
                Character.FORMAT.toInt() ||
                c.code == 0x180E
        // Supplementary-plane Cf (tag chars) is
        // a surrogate pair — spacing/mark scans
        // skip it whole, like stripArabic-
        // Diacritics' code-point loop.
        // Round 49 Area C: supplementary
        // variation selectors (U+E0100-U+E01EF)
        // skip whole too — a label carrying one
        // (حوالہ<VS> / حوالۂ<VS>) never stripped,
        // and one trailing the value survived
        // the end trim.
        fun supplementaryCfWidth(at: Int): Int {
            if (at + 1 >= raw.length ||
                !raw[at].isHighSurrogate()
            ) {
                return 0
            }
            val codePoint =
                Character.codePointAt(raw, at)
            // Round 52 Area C (F5): supplementary
            // Mn/Mc/Me marks skip whole too, the
            // shared fold predicate's classes —
            // حوال<U+1D165>ہ: (U+1D165, Mc) kept
            // its label while the fold dropped
            // the mark.
            val type = Character.getType(codePoint)
            return if (codePoint > 0xFFFF &&
                (type == Character.FORMAT.toInt() ||
                    type ==
                    Character.NON_SPACING_MARK.toInt() ||
                    type ==
                    Character.COMBINING_SPACING_MARK
                        .toInt() ||
                    type ==
                    Character.ENCLOSING_MARK.toInt() ||
                    codePoint in 0xE0100..0xE01EF)
            ) {
                2
            } else {
                0
            }
        }
        fun skipSpacing(from: Int): Int {
            var j = from
            while (j < raw.length) {
                val width = supplementaryCfWidth(j)
                if (width > 0) {
                    j += width
                } else if (isSpacing(raw[j])) {
                    j++
                } else {
                    break
                }
            }
            return j
        }
        // Round 50 Area C (F2): the label judge
        // reads the ONE shared fold-mark
        // predicate — it missed U+0300-U+036F,
        // U+0610-U+0615, U+0674 and U+034F the
        // fold drops, so حوال\u0301ہ: کتاب kept
        // its label whole. Spacing/format
        // controls join as before.
        fun isLabelMark(c: Char): Boolean =
            isSharedFoldMark(c) || isSpacing(c)
        // Match [word] at [from], letters with any
        // marks/format controls between them,
        // bounded. Returns end index or -1. The
        // final ہ of حوالہ accepts ه/ة/ۃ.
        fun matchWord(from: Int, word: String): Int {
            var i = from
            var matched = 0
            while (matched < word.length &&
                i < raw.length && i - from <= 256
            ) {
                val width = supplementaryCfWidth(i)
                if (width > 0) {
                    i += width
                    continue
                }
                val c = raw[i]
                when {
                    // Round 61 Area C (F12): a
                    // space inside a multi-word
                    // label (Works cited /
                    // فہرست حوالہ جات) matches
                    // the raw spacing — the
                    // mark skip ate it and the
                    // next letter never met
                    // the label's space, so no
                    // multi-word label ever
                    // stripped.
                    word[matched] == ' ' &&
                        isSpacing(c) -> {
                        matched++
                        i++
                    }
                    isLabelMark(c) -> i++
                    // Round 53 Area C (F12):
                    // Latin labels match
                    // case-insensitively
                    // (Reference:/Ref:).
                    c == word[matched] ||
                        (c.code < 128 &&
                            word[matched].code < 128 &&
                            c.lowercaseChar() ==
                            word[matched]) ||
                        (matched == word.lastIndex &&
                            word == "حوالہ" &&
                            (c == 'ه' || c == 'ة' ||
                                c == 'ۃ' ||
                                // Round 49 Area C:
                                // ۂ / ۀ final forms
                                // (حوالۂ / حوالۀ) are
                                // the same label.
                                c == '\u06C2' ||
                                c == '\u06C0')) -> {
                        matched++
                        i++
                    }
                    else -> return -1
                }
            }
            return if (matched == word.length) i else -1
        }
        fun skipMarks(from: Int): Int {
            var j = from
            while (j < raw.length &&
                j - from <= 256
            ) {
                val width = supplementaryCfWidth(j)
                if (width > 0) {
                    j += width
                } else if (isLabelMark(raw[j])) {
                    j++
                } else {
                    break
                }
            }
            return j
        }
        // Round 48 Area C: the Arabic comma
        // (and its ASCII / fullwidth twins) is
        // a separator like the Arabic
        // semicolon -- "\u062d\u0648\u0627\u0644\u06c1\u060c value"
        // kept the label whole. Fullwidth
        // brackets and guillemets wrap like
        // ()/[]/{} with matching closers.
        // Round 49 Area C: equals, pipe and
        // tilde (and fullwidth twins) separate
        // like the colon — "حوالہ = کتاب" kept
        // the label whole.
        // Round 50 Area C (F4): separators read
        // the ONE shared table (ordinal dedup
        // too) — slash/underscore/plus/
        // asterisk/backslash separate like the
        // colon (حوالہ/کتاب kept its label,
        // حوالہ / کتاب stranded "/ کتاب").
        fun isSeparator(c: Char): Boolean =
            c in SHARED_LABEL_SEPARATOR_CHARS
        // Round 49 Area C: angle, double-angle,
        // corner, tortoise-shell and single
        // guillemet pairs wrap like the rest.
        // Round 50 Area C (F4): bracket pairs
        // read the ONE shared table (ordinal
        // dedup too) — 〖〗/〘〙/〚〛/｢｣/⟪⟫ wrap
        // like the rest, matching closer only.
        fun closingFor(open: Char): Char =
            SHARED_BRACKET_PAIRS
                .firstOrNull { it.first == open }
                ?.second ?: '}'
        // Round 61 Area C (F2): an opener
        // may carry two closers (\u301D
        // closes \u301E or \u301F) — any
        // listed closer wraps.
        fun closersFor(open: Char): Set<Char> =
            SHARED_BRACKET_PAIRS
                .filter { it.first == open }
                .map { it.second }
                .toSet()
                .ifEmpty { setOf('}') }
        fun isOpeningBracket(c: Char): Boolean =
            SHARED_BRACKET_PAIRS.any { it.first == c }
        var valueStart = skipSpacing(0)
        val wrapping = mutableListOf<Char>()
        var labelsStripped = 0
        while (labelsStripped < 8) {
            var i = skipSpacing(valueStart)
            val openedHere = mutableListOf<Char>()
            while (i < raw.length &&
                isOpeningBracket(raw[i]) &&
                openedHere.size < 8
            ) {
                openedHere.add(raw[i])
                i = skipSpacing(i + 1)
            }
            // Round 53 Area C (F12): the
            // Reference:/Ref:/المرجع: labels
            // strip like حوالہ: — a hawala
            // carrying one read twice under
            // the card's Source line. They
            // are labels only with a
            // separator (or bracket close /
            // end) after them, never
            // content ("Reference book..."
            // keeps whole).
            val hawalaEnd = matchWord(i, "حوالہ")
            // Round 54 Area C (F11): Source: /
            // hawala: labels beside Reference:/
            // Ref:/المرجع:.
            val labelWord = if (hawalaEnd >= 0) {
                "حوالہ"
            } else {
                listOf(
                    // Round 58 Area C (F12):
                    // references / sources /
                    // citations / footnote(s) /
                    // endnote(s), bare مراجع,
                    // حوالات and حاشیہ/حواشی
                    // strip like the rest —
                    // plurals before their
                    // singular prefixes.
                    "references", "sources",
                    "citations", "footnotes",
                    "footnote", "endnotes",
                    "endnote", "مراجع",
                    "حوالات", "حواشی", "حاشیہ",
                    // Round 59 Area C (F12):
                    // Refs / Cited / See /
                    // Vide / foot-note /
                    // end-note / source list /
                    // المصادر / الحواشی strip
                    // like the rest (longer
                    // forms before their
                    // prefixes below).
                    // Round 60 Area C (F12):
                    // Works cited / Further
                    // reading / Reference list /
                    // Literature / Cf / ibid /
                    // op cit / loc cit and the
                    // Urdu/Arabic kin strip like
                    // the rest (longer forms
                    // before their prefixes).
                    "works cited",
                    "further reading",
                    "reference list",
                    "literature", "cf",
                    "ibid", "op. cit",
                    "op cit", "loc. cit",
                    "loc cit",
                    "قائمة المصادر",
                    "فہرست مصادر",
                    "مصادر و مراجع",
                    "انظر", "راجع", "دیکھیں",
                    "ملاحظہ",
                    // Round 61 Area C (F12):
                    // Further references /
                    // Works consulted / Select
                    // bibliography / List of
                    // references and the
                    // Urdu/Arabic kin strip like
                    // the rest (longer forms
                    // before their prefixes).
                    "further references",
                    "works consulted",
                    "select bibliography",
                    "list of references",
                    "فہرست حوالہ جات",
                    "مآخذ", "منابع",
                    // Round 62 Area C (F12):
                    // Suggested / Recommended
                    // reading, Selected /
                    // Additional references,
                    // Cited works and the
                    // Urdu/Arabic kin strip
                    // like the rest (longer
                    // forms before their
                    // prefixes).
                    "suggested reading",
                    "recommended reading",
                    "selected references",
                    "additional references",
                    "cited works",
                    "المآخذ", "المنابع",
                    "فہرست مراجع",
                    "قائمة المراجع",
                    // Round 63 Area C (F12):
                    // Suggested / Recommended
                    // references, Additional /
                    // Selected reading, Cited
                    // references, List of
                    // sources, Sources cited,
                    // Bibliography list strip
                    // like the rest.
                    "suggested references",
                    "recommended references",
                    "additional reading",
                    "selected reading",
                    "cited references",
                    "list of sources",
                    "sources cited",
                    "bibliography list",
                    // Round 64 Area C (F10):
                    // works referenced /
                    // references cited /
                    // cited sources / source
                    // references / reading
                    // list / further sources /
                    // selected / additional /
                    // recommended / suggested
                    // sources / bibliographic
                    // references / works cited
                    // list strip like the rest.
                    "works referenced",
                    "references cited",
                    "cited sources",
                    "source references",
                    "reading list",
                    "further sources",
                    "selected sources",
                    "additional sources",
                    "recommended sources",
                    "suggested sources",
                    "bibliographic references",
                    "works cited list",
                    "list of works cited",
                    "refs", "cited", "see",
                    "vide", "foot-note",
                    "end-note", "source list",
                    "المصادر", "الحواشی",
                    // Round 57 Area C (F7):
                    // ماخذات before its prefix
                    // ماخذ below.
                    "ماخذات",
                    // Round 55 Area C (F11):
                    // bare مرجع: beside المرجع:.
                    "المرجع", "مرجع", "reference",
                    "ref", "source", "hawala",
                    // Round 56 Area C (F7):
                    // Citation: / ماخذ: / مصدر:
                    // labels strip like the rest
                    // (separator required, bare
                    // content keeps whole).
                    "citation", "ماخذ", "مصدر",
                    // Round 57 Area C (F7):
                    // المراجع / مصادر /
                    // ماخذات / حوالے /
                    // Bibliography / کتابیات
                    // labels strip like the
                    // rest (ماخذات before
                    // ماخذ, its prefix).
                    "المراجع",
                    "مصادر", "حوالے",
                    "bibliography", "کتابیات"
                // Round 63/64 Area C (F12) root
                // fix: LONGEST label wins. The
                // hand-ordered list let an early
                // prefix shadow a longer label
                // behind it — "sources" claimed
                // "Sources cited:" and
                // "references" claimed
                // "References cited:", the
                // separator check then failed on
                // the stranded word and the whole
                // label kept. Sorting by length
                // makes every longer form win
                // over its prefixes, whatever
                // order rounds appended them in.
                ).sortedByDescending { it.length }
                    .firstOrNull { label ->
                        matchWord(i, label) >= 0
                    }
            }
            val labelEnd = if (hawalaEnd >= 0) {
                hawalaEnd
            } else if (labelWord != null) {
                matchWord(i, labelWord)
            } else {
                -1
            }
            if (labelEnd < 0) break
            val isHawala = hawalaEnd >= 0
            var j = skipMarks(labelEnd)
            // Optional suffix words: a label
            // only when a separator or the end
            // follows them.
            // Round 53 Area C (F12): optional
            // نمبر — حوالہ نمبر: strips whole,
            // not حوالہ alone stranding
            // "نمبر: value".
            // Round 54 Area C (F11): حوالہ
            // جات نمبر (both suffixes),
            // Reference number / Ref no /
            // hawala number, المرجع رقم.
            val suffixSequences: List<List<String>> =
                when (labelWord) {
                    "حوالہ" -> listOf(
                        listOf("جات", "نمبر"),
                        listOf("جات"),
                        listOf("نمبر")
                    )
                    // Round 55 Area C (F11):
                    // المرجع نمبر / مرجع نمبر,
                    // and Source number.
                    "المرجع", "مرجع",
                    // Round 56 Area C (F7):
                    // ماخذ نمبر / مصدر رقم too.
                    // Round 57 Area C (F7):
                    // المراجع / مصادر /
                    // ماخذات / حوالے / کتابیات
                    // رقم/نمبر too.
                    "ماخذ", "مصدر", "المراجع",
                    "مصادر", "ماخذات", "حوالے",
                    "کتابیات",
                    // Round 58 Area C (F12).
                    "مراجع", "حوالات", "حواشی",
                    "حاشیہ",
                    // Round 59 Area C (F12).
                    "المصادر", "الحواشی",
                    // Round 60 Area C (F12).
                    "قائمة المصادر",
                    "فہرست مصادر",
                    "مصادر و مراجع",
                    "انظر", "راجع", "دیکھیں",
                    "ملاحظہ",
                    // Round 61 Area C (F12).
                    "فہرست حوالہ جات",
                    "مآخذ", "منابع",
                    // Round 62 Area C (F12).
                    "المآخذ", "المنابع",
                    "فہرست مراجع",
                    "قائمة المراجع" ->
                    listOf(
                        listOf("رقم"),
                        listOf("نمبر")
                    )
                    "reference", "ref", "hawala",
                    "source", "citation",
                    "bibliography",
                    // Round 58 Area C (F12).
                    "references", "sources",
                    "citations", "footnotes",
                    "footnote", "endnotes",
                    "endnote",
                    // Round 59 Area C (F12).
                    "refs", "cited", "see",
                    "vide", "foot-note",
                    "end-note", "source list",
                    // Round 60 Area C (F12).
                    "works cited",
                    "further reading",
                    "reference list",
                    "literature", "cf",
                    "ibid", "op. cit",
                    "op cit", "loc. cit",
                    "loc cit",
                    // Round 61 Area C (F12).
                    "further references",
                    "works consulted",
                    "select bibliography",
                    "list of references",
                    // Round 62 Area C (F12).
                    "suggested reading",
                    "recommended reading",
                    "selected references",
                    "additional references",
                    "cited works",
                    // Round 63 Area C (F12).
                    "suggested references",
                    "recommended references",
                    "additional reading",
                    "selected reading",
                    "cited references",
                    "list of sources",
                    "sources cited",
                    "bibliography list",
                    // Round 64 Area C (F10).
                    "works referenced",
                    "references cited",
                    "cited sources",
                    "source references",
                    "reading list",
                    "further sources",
                    "selected sources",
                    "additional sources",
                    "recommended sources",
                    "suggested sources",
                    "bibliographic references",
                    "works cited list",
                    "list of works cited" ->
                        listOf(
                            listOf("number"),
                            listOf("no")
                        )
                    else -> emptyList()
                }
            var suffixEnd = -1
            var suffixWords = emptyList<String>()
            for (sequence in suffixSequences) {
                var at = j
                // Round 55 Area C (F11):
                // "Ref. no:" — the label's
                // abbreviation dot rides
                // before the suffix word.
                if (at < raw.length &&
                    raw[at] == '.' &&
                    labelWord != null &&
                    labelWord in setOf(
                        "reference", "ref",
                        "source", "hawala",
                        "citation", "bibliography",
                        // Round 58 Area C (F12).
                        "references", "sources",
                        "citations", "footnotes",
                        "footnote", "endnotes",
                        "endnote", "refs", "cited",
                        "see", "vide",
                        "foot-note", "end-note",
                        "source list",
                        // Round 60 Area C (F12):
                        // Cf. / ibid. abbreviation
                        // dot before the suffix.
                        "works cited",
                        "further reading",
                        "reference list",
                        "literature", "cf",
                        "ibid", "op cit",
                        "loc cit",
                        // Round 61 Area C (F12).
                        "further references",
                        "works consulted",
                        "select bibliography",
                        "list of references",
                        // Round 62 Area C
                        // (F12).
                        "suggested reading",
                        "recommended reading",
                        "selected references",
                        "additional references",
                        "cited works",
                        // Round 63 Area C (F12).
                        "suggested references",
                        "recommended references",
                        "additional reading",
                        "selected reading",
                        "cited references",
                        "list of sources",
                        "sources cited",
                        "bibliography list",
                        // Round 64 Area C (F10).
                        "works referenced",
                        "references cited",
                        "cited sources",
                        "source references",
                        "reading list",
                        "further sources",
                        "selected sources",
                        "additional sources",
                        "recommended sources",
                        "suggested sources",
                        "bibliographic references",
                        "works cited list",
                        "list of works cited"
                    )
                ) {
                    at = skipMarks(at + 1)
                }
                var matched = true
                for (word in sequence) {
                    val end = matchWord(at, word)
                    if (end <= 0) {
                        matched = false
                        break
                    }
                    at = skipMarks(end)
                }
                if (matched) {
                    suffixEnd = at
                    suffixWords = sequence
                    break
                }
            }
            val jaatEnd = suffixEnd
            var hasJaat = false
            if (jaatEnd > 0) {
                val afterJaat = jaatEnd
                if (afterJaat >= raw.length ||
                    isSeparator(raw[afterJaat]) ||
                    (openedHere.isNotEmpty() &&
                        raw[afterJaat] in
                        closersFor(openedHere.last()))
                ) {
                    hasJaat = true
                    j = afterJaat
                } else if (suffixWords.isNotEmpty() &&
                    afterJaat < raw.length &&
                    !(isHawala && (
                        matchWord(afterJaat, "کی") >= 0 ||
                            matchWord(afterJaat, "کا") >= 0 ||
                            matchWord(afterJaat, "کے") >= 0
                        ))
                ) {
                    // Round 54 Area C (F11): a
                    // suffixed label strips
                    // colon-less too — Reference
                    // number <value> / Ref no
                    // <value> / المرجع رقم <value>
                    // / hawala number <value>.
                    // The bare label alone still
                    // needs its separator
                    // ("Reference book..." keeps).
                    hasJaat = true
                    j = afterJaat
                } else if (isHawala &&
                    suffixWords.lastOrNull() ==
                    "نمبر" &&
                    matchWord(afterJaat, "کی") < 0 &&
                    matchWord(afterJaat, "کا") < 0 &&
                    matchWord(afterJaat, "کے") < 0
                ) {
                    // Colon-less حوالہ نمبر /
                    // حوالہ جات نمبر <value>
                    // strips whole like
                    // colon-less حوالہ <value>;
                    // a possessive after نمبر
                    // (حوالہ نمبر کی کتاب) is
                    // content and keeps whole.
                    hasJaat = true
                    j = afterJaat
                }
            }
            when {
                j < raw.length && isSeparator(raw[j]) -> {
                    valueStart = j + 1
                    wrapping.addAll(openedHere)
                    labelsStripped++
                }
                openedHere.isNotEmpty() &&
                    j < raw.length &&
                    raw[j] in
                    closersFor(openedHere.last()) -> {
                    // "(حوالہ) value" / "[حوالہ]
                    // value" — outer brackets, if
                    // any, still wrap the value.
                    valueStart = j + 1
                    wrapping.addAll(
                        openedHere.dropLast(1)
                    )
                    labelsStripped++
                }
                j >= raw.length -> {
                    valueStart = j
                    labelsStripped++
                }
                hasJaat && j > labelEnd -> {
                    // Colon-less حوالہ نمبر
                    // <value> (see above).
                    valueStart = j
                    wrapping.addAll(openedHere)
                    labelsStripped++
                }
                isHawala && !hasJaat &&
                    j > labelEnd -> {
                    // Colon-less label: spacing after
                    // it separates label from value —
                    // unless the next word is a
                    // possessive (حوالہ کی کتاب is
                    // content, never a label), or a
                    // جات phrase with no separator
                    // (حوالہ جات کی کتاب likewise).
                    val possessive =
                        matchWord(j, "کی") > 0 ||
                            matchWord(j, "کا") > 0 ||
                            matchWord(j, "کے") > 0 ||
                            jaatEnd > 0
                    if (possessive) break
                    valueStart = j
                    wrapping.addAll(openedHere)
                    labelsStripped++
                }
                else -> break
            }
        }
        val valueFirst = skipSpacing(valueStart)
        if (valueFirst >= raw.length) return ""
        var valueLast = raw.length - 1
        fun trimValueEnd() {
            while (valueLast > valueFirst) {
                if (isSpacing(raw[valueLast])) {
                    valueLast--
                } else if (valueLast - 1 >=
                    valueFirst &&
                    supplementaryCfWidth(
                        valueLast - 1
                    ) == 2
                ) {
                    valueLast -= 2
                } else {
                    break
                }
            }
        }
        trimValueEnd()
        // "(حوالہ: value)" / "[حوالہ: value]" /
        // "((حوالہ: value))" — the matching
        // closers are the label's wrapping, not
        // the value's. A mismatched closer stays.
        // Round 48 Area C: an EMPTY wrapped
        // value ("\u3010\u062d\u0648\u0627\u0644\u06c1:\u3011",
        // "\u00ab\u062d\u0648\u0627\u0644\u06c1:\u00bb") is "" --
        // the lone closer is the wrapping, not
        // a one-char value.
        while (wrapping.isNotEmpty() &&
            valueLast >= valueFirst &&
            raw[valueLast] in
            closersFor(wrapping.last())
        ) {
            wrapping.removeAt(wrapping.lastIndex)
            valueLast--
            if (valueLast < valueFirst) return ""
            trimValueEnd()
        }
        if (valueLast - valueFirst + 1 >
            MAX_IMPORT_REFERENCE_CHARS
        ) return null
        return raw.substring(valueFirst, valueLast + 1)
    }

    internal fun parseDuroodArray(array: JSONArray?): List<LocalQaEntity> {
        if (array == null) return emptyList()
        // Round 39 Area C (F9): absolute row cap at the
        // parse entry too — an over-cap array rejects
        // whole (the count check then refuses the
        // file) instead of materializing every row.
        if (array.length() > MAX_IMPORT_ROWS) return emptyList()
        val out = ArrayList<LocalQaEntity>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            // Round 30 Area C (P3): trim the id like every
            // other identity field — a padded " qa_1 "
            // imported verbatim, missed every exact-match
            // lookup, and read as distinct from "qa_1" in
            // the duplicate check. Blank-after-trim drops
            // the row (count mismatch rejects the file).
            val id = boundedImportId(
                obj.strOr("id", "")
            ) ?: continue
            val nameUr = obj.strOr("nameUr", "")
            // Round 38 Area C (NEW-6): identity/name
            // bounds reject the row (see policy above).
            if (nameUr.isBlank() ||
                nameUr.length > MAX_IMPORT_TITLE_CHARS
            ) continue
            // Roman-Urdu name (owner order 12 Dec 2026 — Roman mein
            // likhe to bhi aaye): rides as questionEn/titleEn so a
            // Roman query hits the scorer's question-word signal
            // exactly like an Urdu query hits nameUr, and the card
            // title follows in English mode. Blank on an older file.
            val nameRoman = obj.strOr("nameRoman", "")
            if (nameRoman.length > MAX_IMPORT_TITLE_CHARS) {
                continue
            }
            // arabicText is null on fazilat-only posters (58 of 136) —
            // optString would turn JSON null into the text "null",
            // so read it only when it really is a string. The text
            // itself is stored exactly as extracted, airaab and all.
            val arabicText = if (obj.opt("arabicText") is String) {
                obj.strOr("arabicText", "")
            } else {
                ""
            }
            val fazilatUr = obj.strOr("fazilatUr", "")
            val riwayatUr = obj.strOr("riwayatUr", "")
            // The card already prefixes "Source: " — drop the
            // poster's own "حوالہ:" label so it never reads twice.
            // The hawala itself is shown exactly as on the poster;
            // entries without one keep a blank reference and the
            // card hides the Source line (no invented hawala).
            // F15: judge lengths before trim/join.
            if (arabicText.length >
                MAX_IMPORT_ANSWER_CHARS ||
                fazilatUr.length >
                MAX_IMPORT_ANSWER_CHARS ||
                riwayatUr.length >
                MAX_IMPORT_ANSWER_CHARS ||
                arabicText.length + fazilatUr.length +
                riwayatUr.length >
                MAX_IMPORT_ANSWER_CHARS
            ) continue
            val hawalaRaw = obj.strOr("hawalaUr", "")
            // Round 43 Area C: span-judged — a hawala
            // padded past cap+1024 dropped the whole
            // durood row.
            // Round 44 Area C (F8): label + value
            // judged separately (see
            // boundedHawalaReference) — label spacing
            // no longer eats the value's allowance.
            val hawalaUr = boundedHawalaReference(
                hawalaRaw
            ) ?: continue
            val answerParts = mutableListOf<String>()
            if (arabicText.isNotBlank()) answerParts.add(arabicText)
            if (fazilatUr.isNotBlank()) answerParts.add("**فضیلت:**\n$fazilatUr")
            if (riwayatUr.isNotBlank()) answerParts.add("**روایت:**\n$riwayatUr")
            if (answerParts.isEmpty()) continue
            // Round 38 Area C (NEW-6): the composed
            // answer and the hawala are core religious
            // text — over bound rejects the row, never
            // a truncated durood/fazilat/hawala.
            val duroodAnswer = answerParts.joinToString("\n\n")
            if (duroodAnswer.length > MAX_IMPORT_ANSWER_CHARS ||
                hawalaUr.length > MAX_IMPORT_REFERENCE_CHARS
            ) continue
            // Derived once (was twice): the JSON and the
            // fetch text can never drift.
            val duroodKeywords = stringList(
                obj.optJSONArray("keywords")
            )
            val duroodNorm = derivedNormFor(
                obj, listOf(nameUr, nameRoman, fazilatUr),
                duroodKeywords
            )
            out.add(
                LocalQaEntity(
                    id = id,
                    question = nameUr,
                    answer = duroodAnswer,
                    questionUr = nameUr,
                    questionEn = nameRoman,
                    title = nameUr,
                    titleEn = nameRoman,
                    reference = hawalaUr,
                    category = DUROOD_CATEGORY,
                    duroodTextAr = arabicText,
                    // Round 17 Area C (P3): keywordsNorm absent
                    // -> derive from keywords / names, or the
                    // entry is unfindable (fetch matches only
                    // keywordsNormText).
                    // Round 18 Area C (P3-4): the fazilat
                    // words are search terms too — name-
                    // only keywords used to suppress this
                    // derivation.
                    keywordsNormJson =
                        org.json.JSONArray(duroodNorm).toString(),
                    keywordsNormText = com.example.data.local.keywordsToText(
                        duroodNorm,
                        MAX_KEYWORDS_NORM
                    ),
                    keywordsJson = org.json.JSONArray(
                        duroodKeywords
                    ).toString(),
                    keywordsText = com.example.data.local.keywordsToText(
                        duroodKeywords
                    ),
                    // Round 31 Area C (P4): honour an
                    // explicit active=false like the qa/book
                    // imports — a withdrawn Durood imported
                    // active and kept showing.
                    active = parseActiveFlag(obj)
                )
            )
        }
        return out
    }

    // Round 36 Area C (C1): identity fields of a
    // preserved row are canonical on reinsert, like
    // every import/write path — padding never rides
    // through a merge forever.
    internal fun canonicalPreservedQaRows(
        rows: List<LocalQaEntity>
    ): List<LocalQaEntity> = rows.map { row ->
        row.copy(
            id = canonicalIdTrim(row.id),
            category = canonicalImportCategory(
                row.category
            ),
            bookName = row.bookName.trim()
        )
    }

    internal fun canonicalPreservedBookRows(
        rows: List<LocalBookEntity>
    ): List<LocalBookEntity> = rows.map { row ->
        row.copy(
            id = canonicalIdTrim(row.id),
            type = canonicalImportType(row.type),
            source = boundedEnumField(row.source, "drive"),
            darja = canonicalImportDarja(row.darja),
            audience = row.audience?.let {
                canonicalImportAudience(it)
            },
            language = canonicalImportLanguage(
                row.language
            ),
            bookName = row.bookName.trim(),
            topic = row.topic.trim(),
            yearUr = row.yearUr?.trim()
                ?.takeIf { it.isNotEmpty() }
        )
    }

    private suspend fun mergeBooks(db: AppDatabase, newBooks: List<LocalBookEntity>) {
        val dao = db.localBookDao()
        val notes = dao.getByType("notes")
        dao.replaceAll(canonicalPreservedBookRows(notes) + newBooks)
    }

    private suspend fun mergeNotes(db: AppDatabase, newNotes: List<LocalBookEntity>) {
        val dao = db.localBookDao()
        val nonNotes = dao.getNonNotes()
        dao.replaceAll(canonicalPreservedBookRows(nonNotes) + newNotes)
    }

    // Round 66 Area C: id trim with the SAME padding
    // definition as import (boundedTrimmedSpan: NBSP/Cf/
    // invisibles), not plain trim() — a legacy NBSP/Cf-
    // padded id must collide with its clean twin.
    internal fun canonicalIdTrim(id: String): String =
        com.example.data.BackupCodec
            .boundedTrimmedSpan(id, MAX_IMPORT_ID_CHARS)
            ?: id.trim()

    // Round 2 Area C: true when the two files claim a shared id.
    internal fun hasIdCollision(first: Collection<String>, second: Collection<String>): Boolean {
        if (first.isEmpty() || second.isEmpty()) return false
        // Round 66 Area C (P3): preserved legacy rows are
        // id-trimmed before REPLACE reinsert, so compare
        // trimmed on both sides — " x " vs "x" is a collision.
        val secondIds = second.map { canonicalIdTrim(it) }.toSet()
        return first.any { canonicalIdTrim(it) in secondIds }
    }

    private fun fetchManifest(): Manifest? {
        val text = httpGetText(MANIFEST_URL) ?: return null
        // Round 2 Area C: the REMOTE manifest must carry https URLs
        // for every file, starter included. The bundled manifest is
        // exempt (its starter is an APK asset with no URL).
        return parseManifest(text, requireHttpsUrls = true)
    }

    // Round 52 Area C (fresh hunt): manifest
    // numbers judge exact-integral, like Area
    // A's judges — optInt TRUNCATED a fractional
    // version/bytes/count (12.9 read version 12,
    // bytes 100.9 read 100, qa 2220.9 read 2220)
    // and the truncated value then governed the
    // download/count checks. A present
    // fractional or out-of-Int-range number (or
    // numeric string) rejects; an integral
    // number/string reads as before; absent /
    // non-numeric keeps the optInt default.
    internal fun exactManifestInt(
        obj: JSONObject,
        key: String,
        default: Int
    ): Int? {
        if (!obj.has(key) || obj.isNull(key)) {
            return default
        }
        return when (val value = obj.opt(key)) {
            is Number -> {
                val d = value.toDouble()
                if (d.isFinite() &&
                    d == d.toLong().toDouble() &&
                    d >= Int.MIN_VALUE.toDouble() &&
                    d <= Int.MAX_VALUE.toDouble()
                ) {
                    d.toInt()
                } else {
                    null
                }
            }
            is String -> {
                // Round 56 Area C (F15): the
                // manifest string folds like
                // the caps string — every Nd
                // digit, fullwidth ＋－．ｅＥ,
                // ٫ and the small/superscript
                // sign/dot forms — "۱۲" /
                // "１２" / "12٫0" rejected the
                // manifest whole while the
                // caps twin read 12.
                val folded = buildString(
                    value.length
                ) {
                    var index = 0
                    val clean = value.trim()
                    while (index < clean.length) {
                        val cp = Character
                            .codePointAt(clean, index)
                        index += Character
                            .charCount(cp)
                        when {
                            Character.getType(cp) ==
                                Character
                                    .DECIMAL_DIGIT_NUMBER
                                    .toInt() ->
                                append(
                                    '0' + Character
                                        .digit(cp, 10)
                                )
                            // Round 57 Area C
                            // (F15): No/Nl fold
                            // like the caps /
                            // volume judges, and
                            // the WHOLE volume
                            // minus/dot family
                            // plus subscript plus
                            // fold like their
                            // ASCII twins.
                            (Character.getType(cp) ==
                                Character
                                    .OTHER_NUMBER
                                    .toInt() ||
                                Character.getType(cp) ==
                                Character
                                    .LETTER_NUMBER
                                    .toInt()) &&
                                Character
                                    .getNumericValue(
                                        cp
                                    ) >= 0 ->
                                append(
                                    Character
                                        .getNumericValue(
                                            cp
                                        ).toString()
                                )
                            cp == 0xFF0B ||
                                cp == 0xFE62 ||
                                cp == 0x207A ||
                                cp == 0x208A ||
                                // Round 58 Area C
                                // (F5): ➕ plus.
                                // Round 59 (F5):
                                // ✚ / ⊕ too.
                                cp == 0x2795 ||
                                cp == 0x271A ||
                                cp == 0x2295 ||
                                // Round 60 (F5):
                                // ✜✛⨁ plus.
                                cp == 0x271C ||
                                cp == 0x271B ||
                                cp == 0x2A01 ||
                                // Round 61 (F5):
                                // \u2214 / \u2A22
                                // plus.
                                cp == 0x2214 ||
                                cp == 0x2A22 ||
                                // Round 62 (F5):
                                // \u2A23-\u2A28
                                // plus.
                                cp in
                                0x2A23..0x2A28 ->
                                append('+')
                            cp == 0xFF0D ||
                                cp == 0x2212 ||
                                cp == 0x207B ||
                                cp == 0x208B ||
                                cp == 0xFE63 ||
                                cp == 0x2013 ||
                                cp == 0x2014 ||
                                cp == 0x2010 ||
                                cp == 0x2011 ||
                                cp == 0x2012 ||
                                cp == 0x2015 ||
                                cp == 0xFE58 ||
                                cp == 0x2043 ||
                                cp == 0x2E3A ||
                                cp == 0x2E3B ||
                                cp == 0x2E40 ||
                                cp == 0x2796 ||
                                cp == 0x00AD ||
                                // Round 58 (F5):
                                // ⸗ / ⸚ minus.
                                // Round 59 (F5):
                                // ˗ (02D7).
                                cp == 0x2E17 ||
                                cp == 0x2E1A ||
                                cp == 0x02D7 ||
                                // Round 60 (F5):
                                // ⊖∸⊝ minus.
                                cp == 0x2296 ||
                                cp == 0x2238 ||
                                cp == 0x229D ||
                                // Round 61 (F5):
                                // \u2A2A minus.
                                cp == 0x2A2A ||
                                // Round 62 (F5):
                                // \u2A29 minus.
                                cp == 0x2A29 ->
                                append('-')
                            cp == 0xFF0E ||
                                cp == 0x066B ||
                                cp == 0xFE52 ||
                                cp == 0xFF61 ||
                                cp == 0x2024 ||
                                cp == 0x3002 ||
                                cp == 0x00B7 ||
                                cp == 0x30FB ||
                                cp == 0x2027 ||
                                cp == 0xFF65 ||
                                cp == 0x2E31 ||
                                cp == 0x22C5 ||
                                cp == 0x2219 ||
                                cp == 0x2E33 ||
                                cp == 0x2022 ||
                                cp == 0x0387 ||
                                cp == 0x2E30 ||
                                cp == 0x2E32 ||
                                // Round 58 (F5):
                                // ∘ / ᛫ / ‣ / ⸮.
                                // Round 59 (F5):
                                // ᛬ ᛭ ⁛ ⁜ ⁞ ⸭.
                                cp == 0x2218 ||
                                cp == 0x16EB ||
                                cp == 0x2023 ||
                                cp == 0x2E2E ||
                                cp == 0x16EC ||
                                cp == 0x16ED ||
                                cp == 0x205B ||
                                cp == 0x205C ||
                                cp == 0x205E ||
                                cp == 0x2E2D ||
                                // Round 60 (F5):
                                // ⁝⁚ᛪ dot.
                                cp == 0x205D ||
                                cp == 0x205A ||
                                cp == 0x16EA ||
                                // Round 61 (F5):
                                // \u0701 / \u0702
                                // dot.
                                cp == 0x0701 ||
                                cp == 0x0702 ->
                                append('.')
                            cp == 0xFF45 ->
                                append('e')
                            cp == 0xFF25 ->
                                append('E')
                            // Round 58 Area C
                            // (F5): exponent twins
                            // ₑ / ᵉ / ℯ / ⅇ.
                            cp == 0x2091 ||
                                cp == 0x1D49 ||
                                cp == 0x212F ||
                                cp == 0x2147 ||
                                // Round 59 (F5):
                                // ᴱ / ⒠ / ⓔ.
                                cp == 0x1D31 ||
                                cp == 0x24A0 ||
                                cp == 0x24D4 ||
                                // Round 60 (F5):
                                // ᴇ / ℮ exponent.
                                cp == 0x1D07 ||
                                cp == 0x212E ||
                                // Round 61 (F5):
                                // \u24BA exponent.
                                cp == 0x24BA ||
                                // Round 64 Area C
                                // (F11): mathematical
                                // small e forms read
                                // as e (volume/caps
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
                                append('e')
                            cp > 0xFFFF ->
                                appendCodePoint(cp)
                            else ->
                                append(cp.toChar())
                        }
                    }
                }
                val d = folded.toDoubleOrNull()
                when {
                    // Round 62-64 Area C
                    // (F5/F11) root fix: a
                    // digit-bearing string
                    // that does not parse
                    // whole is a MALFORMED
                    // number, not an absent
                    // one — "12ⓠ0" / "12ə0"
                    // (the not-e exponent
                    // guards) silently read
                    // the default 0, while
                    // the fractional twin
                    // "12.5" already rejected.
                    // Pure junk with no digit
                    // keeps the optInt
                    // default ("junk" = 0,
                    // Round 56).
                    d == null ->
                        if (folded.any {
                                it.isDigit()
                            }
                        ) {
                            null
                        } else {
                            default
                        }
                    d.isFinite() &&
                        d == d.toLong().toDouble() &&
                        d >= Int.MIN_VALUE.toDouble() &&
                        d <= Int.MAX_VALUE.toDouble() ->
                        d.toInt()
                    else -> null
                }
            }
            else -> default
        }
    }

    // Round 58 Area C (F6): manifest key
    // aliases, FIRST-PRESENT-WINS — a
    // present canonical (even malformed)
    // never falls through to an alias
    // behind it, and an alias-only
    // manifest reads like the canonical
    // form. dataVersion/fileVersion/ver,
    // size/sizeBytes/byteCount,
    // sha/hash/checksum, counts/
    // entryCounts, qaCount/notesCount/
    // booksCount/duroodCount and
    // link/downloadUrl/href name the same
    // fields.
    private fun manifestIntAlias(
        obj: JSONObject,
        keys: List<String>,
        default: Int
    ): Int? {
        for (key in keys) {
            if (obj.has(key)) {
                return exactManifestInt(
                    obj, key, default
                )
            }
        }
        return default
    }

    private fun manifestStringAlias(
        obj: JSONObject,
        keys: List<String>
    ): String {
        for (key in keys) {
            if (obj.has(key)) {
                return obj.strOr(key, "")
            }
        }
        return ""
    }

    internal fun parseManifest(
        text: String,
        requireHttpsUrls: Boolean = false
    ): Manifest? {
        if (!jsonDepthAcceptable(text)) return null
        val root = JSONObject(text)
        val version = manifestIntAlias(
            root,
            listOf(
                "version", "dataVersion",
                "fileVersion", "ver",
                // Round 59 Area C (F6):
                // versionNumber /
                // version_number / revision.
                "versionNumber",
                "version_number", "revision",
                // Round 60 Area C (F6):
                // buildNumber /
                // manifestVersion /
                // schemaVersion /
                // data_version / file_version
                // and twins.
                "buildNumber", "build_number",
                "build-number",
                "manifestVersion",
                "manifest_version",
                "manifest-version",
                "schemaVersion",
                "schema_version",
                "schema-version",
                "data_version", "data-version",
                "file_version", "file-version",
                // Round 61 Area C (F6):
                // releaseNumber /
                // manifest_number /
                // revisionNumber /
                // contentVersion /
                // packageVersion and twins,
                // first present wins.
                "releaseNumber", "revisionNumber", "contentVersion",
                "packageVersion", "release_number", "revision_number",
                "content_version", "package_version", "release-number",
                "revision-number", "content-version", "package-version",
                "manifest_number", "manifest-number",
                // Round 62 Area C (F6):
                // manifestNumber /
                // releaseVersion /
                // buildVersion /
                // datasetVersion /
                // bundleVersion and twins,
                // first present wins.
                "manifestNumber", "releaseVersion", "buildVersion",
                "datasetVersion", "bundleVersion", "manifest_number",
                "release_version", "build_version", "dataset_version",
                "bundle_version", "manifest-number", "release-version",
                "build-version", "dataset-version", "bundle-version",
                // Round 64 Area C (F4):
                // version-number /
                // datasetNumber /
                // bundleNumber /
                // contentNumber /
                // packageNumber /
                // versionCode and twins,
                // first present wins
                // (canonical first).
                "version-number", "datasetNumber", "dataset_number",
                "dataset-number", "bundleNumber", "bundle_number",
                "bundle-number", "contentNumber", "content_number",
                "content-number", "packageNumber", "package_number",
                "package-number", "versionCode", "version_code",
                "version-code"
            ),
            0
        ) ?: return null
        if (version <= 0) return null
        val files = root.optJSONObject("files") ?: return null
        val rejected = mutableSetOf<String>()
        fun parseFile(key: String): ManifestFile? {
            // Round 3 Area C: present-but-invalid is tracked as
            // rejected (absent stays absent) so syncNow retries
            // books/durood rejections too, not only starter.
            fun reject(): ManifestFile? {
                rejected.add(key)
                return null
            }
            val obj = files.optJSONObject(key) ?: return null
            val url = manifestStringAlias(
                obj,
                listOf(
                    "url", "link", "downloadUrl",
                    "href",
                    // Round 59 Area C (F6):
                    // fileUrl / download_link /
                    // sourceUrl and twins.
                    "fileUrl", "file_url",
                    "download_link",
                    "downloadLink",
                    "sourceUrl", "source_url",
                    // Round 60 Area C (F6):
                    // uri / downloadUri /
                    // remoteUrl / cdnUrl /
                    // assetUrl and twins.
                    "uri", "downloadUri",
                    "download_uri",
                    "download-uri", "remoteUrl",
                    "remote_url", "remote-url",
                    "cdnUrl", "cdn_url",
                    "cdn-url", "assetUrl",
                    "asset_url", "asset-url",
                    // Round 61 Area C (F6):
                    // directUrl and twins.
                    "directUrl", "direct_url", "direct-url",
                    // Round 62 Area C (F6):
                    // contentUrl / bundleUrl /
                    // packageUrl and twins.
                    "contentUrl", "bundleUrl", "packageUrl",
                    "content_url", "bundle_url", "package_url",
                    "content-url", "bundle-url", "package-url",
                    // Round 63 Area C (F6):
                    // dataUrl / contentLink /
                    // bundleLink /
                    // packageLink and twins,
                    // plus the kebab
                    // file-url / source-url.
                    "dataUrl", "data_url", "data-url",
                    "contentLink", "content_link", "content-link",
                    "bundleLink", "bundle_link", "bundle-link",
                    "packageLink", "package_link", "package-link",
                    "file-url", "source-url",
                    // Round 64 Area C (F4):
                    // download_url/-url,
                    // fileLink / sourceLink /
                    // dataLink / assetLink /
                    // remoteLink / cdnLink /
                    // directLink, fileUri /
                    // sourceUri / dataUri /
                    // contentUri and twins.
                    "download_url", "download-url", "fileLink",
                    "file_link", "file-link", "sourceLink",
                    "source_link", "source-link", "dataLink",
                    "data_link", "data-link", "assetLink",
                    "asset_link", "asset-link", "remoteLink",
                    "remote_link", "remote-link", "cdnLink",
                    "cdn_link", "cdn-link", "directLink",
                    "direct_link", "direct-link", "fileUri",
                    "file_uri", "file-uri", "sourceUri",
                    "source_uri", "source-uri", "dataUri",
                    "data_uri", "data-uri", "contentUri",
                    "content_uri", "content-uri"
                )
            ).trim()
            // The bundled manifest has no URL (the file is an asset);
            // the remote manifest must have one. The durood file is
            // download-only (never bundled), so it needs one too.
            // Round 2 Area C: https required for the starter too on
            // the remote manifest — it was the one file whose URL
            // was never checked, so a downgraded http starter URL
            // would have been downloaded as-is.
            // Round 3 Area C: scheme compare is case-insensitive
            // ("HTTPS://…" is a valid https URL the old check
            // rejected, silently dropping the update).
            // Round 31 Area C (P4): strict URL, not a
            // scheme prefix — "https://trusted@evil/x",
            // "https:///path" (no host) and a URL with
            // spaces passed the prefix check and were
            // downloaded as-is. The announcement
            // validator is the one strict rule (https,
            // real host, no userinfo/whitespace, bounded
            // port/length).
            if ((requireHttpsUrls || key == KEY_BOOKS || key == KEY_DUROOD) &&
                !isValidHttpUrlWithHost(url)
            ) return reject()
            val entries = listOf(
                "entries", "counts",
                "entryCounts",
                // Round 59 Area C (F6):
                // entryCount names the
                // counts object too.
                "entryCount",
                // Round 60 Area C (F6):
                // totals / recordCounts /
                // itemCounts name the counts
                // object too (twins too).
                "totals", "recordCounts",
                "record_counts",
                "record-counts", "itemCounts",
                "item_counts", "item-counts",
                // Round 63 Area C (F6):
                // entry_counts /
                // entry-counts /
                // entry_count /
                // recordTotals /
                // itemTotals name the
                // counts object too.
                "entry_counts",
                "entry-counts",
                "entry_count",
                "recordTotals",
                "record_totals",
                "record-totals",
                "itemTotals",
                "item_totals",
                "item-totals",
                // Round 64 Area C (F4):
                // entryTotals names the
                // counts object too.
                "entryTotals", "entry_totals", "entry-totals"
            ).firstNotNullOfOrNull { alias ->
                if (obj.has(alias)) {
                    // First present wins, even
                    // when it is no object.
                    obj.optJSONObject(alias)
                        ?: JSONObject()
                } else {
                    null
                }
            }
            // Round 1 Area C: a manifest entry with no/oversized byte
            // count or a malformed hash is not downloadable — reject
            // the entry instead of trusting it as a size bound.
            val declaredBytes = manifestIntAlias(
                obj,
                listOf(
                    "bytes", "size", "sizeBytes",
                    "byteCount",
                    // Round 59 Area C (F6):
                    // fileSize / file_size /
                    // contentLength.
                    "fileSize", "file_size",
                    "contentLength",
                    "content_length",
                    // Round 60 Area C (F6):
                    // length / totalBytes /
                    // byteSize / fileLength /
                    // contentSize and twins.
                    "length", "totalBytes",
                    "total_bytes", "total-bytes",
                    "byteSize", "byte_size",
                    "byte-size", "fileLength",
                    "file_length", "file-length",
                    "contentSize",
                    "content_size",
                    "content-size",
                    // Round 61 Area C (F6):
                    // fileSizeBytes /
                    // totalSize / payloadSize /
                    // octetLength and twins.
                    "fileSizeBytes", "totalSize", "payloadSize",
                    "octetLength", "file_size_bytes", "total_size",
                    "payload_size", "octet_length", "file-size-bytes",
                    "total-size", "payload-size", "octet-length",
                    // Round 62 Area C (F6):
                    // payloadBytes /
                    // byteLength /
                    // downloadSize and twins.
                    "payloadBytes", "byteLength", "downloadSize",
                    "payload_bytes", "byte_length", "download_size",
                    "payload-bytes", "byte-length", "download-size",
                    // Round 63 Area C (F6):
                    // contentBytes /
                    // dataBytes /
                    // downloadBytes and
                    // twins, plus kebab
                    // content-length.
                    "contentBytes", "content_bytes", "content-bytes",
                    "dataBytes", "data_bytes", "data-bytes",
                    "downloadBytes", "download_bytes", "download-bytes",
                    "content-length",
                    // Round 64 Area C (F4):
                    // size_bytes / byte_count /
                    // dataSize /
                    // downloadLength /
                    // bundleBytes /
                    // packageBytes and twins.
                    "size_bytes", "size-bytes", "byte_count",
                    "byte-count", "dataSize", "data_size",
                    "data-size", "downloadLength", "download_length",
                    "download-length", "bundleBytes", "bundle_bytes",
                    "bundle-bytes", "packageBytes", "package_bytes",
                    "package-bytes"
                ),
                0
            ) ?: return reject()
            val declaredSha = manifestStringAlias(
                obj,
                listOf(
                    "sha256", "sha", "hash",
                    "checksum",
                    // Round 59 Area C (F6):
                    // digest / sha_256.
                    "digest", "sha_256",
                    "sha-256",
                    // Round 60 Area C (F6):
                    // sha256Hash / hashValue /
                    // fingerprint and twins.
                    "sha256Hash", "sha256_hash",
                    "sha256-hash", "hashValue",
                    "hash_value", "hash-value",
                    "fingerprint",
                    // Round 61 Area C (F6):
                    // sha256Checksum /
                    // contentHash and twins.
                    "sha256Checksum", "contentHash", "sha256_checksum",
                    "content_hash", "sha256-checksum", "content-hash",
                    // Round 62 Area C (F6):
                    // fileHash /
                    // checksumSha256 /
                    // hashSha256 /
                    // digestSha256 and twins.
                    "fileHash", "checksumSha256", "hashSha256",
                    "digestSha256", "file_hash", "checksum_sha256",
                    "hash_sha256", "digest_sha256", "file-hash",
                    "checksum-sha256", "hash-sha256", "digest-sha256",
                    // Round 63 Area C (F6):
                    // sha256Digest /
                    // fileSha256 /
                    // contentSha256 and
                    // twins.
                    "sha256Digest", "sha256_digest", "sha256-digest",
                    "fileSha256", "file_sha256", "file-sha256",
                    "contentSha256", "content_sha256", "content-sha256",
                    // Round 64 Area C (F4):
                    // dataSha256 /
                    // bundleSha256 /
                    // packageSha256 /
                    // sha256Value /
                    // fileChecksum /
                    // contentChecksum /
                    // dataChecksum and twins.
                    "dataSha256", "data_sha256", "data-sha256",
                    "bundleSha256", "bundle_sha256", "bundle-sha256",
                    "packageSha256", "package_sha256", "package-sha256",
                    "sha256Value", "sha256_value", "sha256-value",
                    "fileChecksum", "file_checksum", "file-checksum",
                    "contentChecksum", "content_checksum", "content-checksum",
                    "dataChecksum", "data_checksum", "data-checksum"
                )
            )
            if (declaredBytes !in 1..MAX_DATA_FILE_BYTES) return reject()
            if (!declaredSha.matches(Regex("[0-9a-fA-F]{64}"))) return reject()
            // Round 3 Area C: per-file version must be positive
            // (an explicit 0/negative version imported as
            // "version 0" and then never updated), and entry
            // counts must not be negative (a negative count
            // skipped every count check).
            val fileVersion = manifestIntAlias(
                obj,
                listOf(
                    "version", "dataVersion",
                    "fileVersion", "ver",
                    // Round 59 Area C (F6).
                    "versionNumber",
                    "version_number", "revision",
                    // Round 60 Area C (F6).
                    "buildNumber",
                    "build_number",
                    "build-number",
                    "manifestVersion",
                    "manifest_version",
                    "manifest-version",
                    "schemaVersion",
                    "schema_version",
                    "schema-version",
                    "data_version",
                    "data-version",
                    "file_version",
                    "file-version",
                    // Round 61 Area C (F6).
                    "releaseNumber", "revisionNumber", "contentVersion",
                    "packageVersion", "release_number", "revision_number",
                    "content_version", "package_version", "release-number",
                    "revision-number", "content-version", "package-version",
                    "manifest_number", "manifest-number",
                    // Round 62 Area C (F6).
                    "manifestNumber", "releaseVersion", "buildVersion",
                    "datasetVersion", "bundleVersion", "manifest_number",
                    "release_version", "build_version", "dataset_version",
                    "bundle_version", "manifest-number", "release-version",
                    "build-version", "dataset-version", "bundle-version",
                    // Round 64 Area C (F4):
                    // version-number /
                    // datasetNumber /
                    // bundleNumber /
                    // contentNumber /
                    // packageNumber /
                    // versionCode and twins,
                    // first present wins
                    // (canonical first).
                    "version-number", "datasetNumber", "dataset_number",
                    "dataset-number", "bundleNumber", "bundle_number",
                    "bundle-number", "contentNumber", "content_number",
                    "content-number", "packageNumber", "package_number",
                    "package-number", "versionCode", "version_code",
                    "version-code"
                ),
                version
            ) ?: return reject()
            if (fileVersion <= 0) return reject()
            // Count aliases read inside the
            // entries object first, then at
            // file level (qaCount beside
            // entries.qa), first present
            // wins at each level.
            fun countOf(
                name: String,
                aliases: List<String>
            ): Int {
                val keys = listOf(name) + aliases
                val inEntries = entries?.let {
                    if (keys.any { key ->
                            it.has(key)
                        }
                    ) {
                        manifestIntAlias(
                            it, keys, 0
                        )
                    } else {
                        null
                    }
                }
                if (inEntries != null) {
                    return inEntries
                }
                if (entries != null &&
                    keys.any { entries.has(it) }
                ) {
                    return -1
                }
                if (aliases.any { obj.has(it) }) {
                    return manifestIntAlias(
                        obj, aliases, 0
                    ) ?: -1
                }
                return 0
            }
            // Round 59 Area C (F6):
            // qaTotal / notesTotal /
            // booksTotal / duroodTotal
            // (and snake twins) name the
            // counts, first present wins
            // inside entries, then at
            // file level.
            val counts = listOf(
                countOf(
                    "qa",
                    listOf(
                        "qaCount", "qaTotal",
                        "qa_count", "qa_total",
                        // Round 60 Area C (F6): qaEntries / totalQa / qa_items twins.
                        "qaEntries", "totalQa",
                        "qa_items", "qa_entries",
                        "total_qa", "qaItems",
                        "qa-items"
                    )
                ),
                countOf(
                    "notes",
                    listOf(
                        "notesCount",
                        "notesTotal",
                        "notes_count",
                        "notes_total",
                        // Round 60 Area C (F6): notesEntries / totalNotes / notes_items twins.
                        "notesEntries", "totalNotes",
                        "notes_items", "notes_entries",
                        "total_notes", "notesItems",
                        "notes-items"
                    )
                ),
                countOf(
                    "books",
                    listOf(
                        "booksCount",
                        "booksTotal",
                        "books_count",
                        "books_total",
                        // Round 60 Area C (F6): booksEntries / totalBooks / books_items twins.
                        "booksEntries", "totalBooks",
                        "books_items", "books_entries",
                        "total_books", "booksItems",
                        "books-items"
                    )
                ),
                countOf(
                    "durood",
                    listOf(
                        "duroodCount",
                        "duroodTotal",
                        "durood_count",
                        "durood_total",
                        // Round 60 Area C (F6): duroodEntries / totalDurood / durood_items twins.
                        "duroodEntries", "totalDurood",
                        "durood_items", "durood_entries",
                        "total_durood", "duroodItems",
                        "durood-items"
                    )
                )
            )
            // A fractional count reads as the -1
            // sentinel and rejects here, like a
            // negative count.
            if (counts.any { it < 0 }) return reject()
            // Round 42 Area C (F4): zero counts reject
            // per file kind at the manifest too.
            val requiredCounts = when (key) {
                KEY_STARTER -> counts.take(3)
                KEY_BOOKS -> listOf(counts[2])
                KEY_DUROOD -> listOf(counts[3])
                else -> emptyList()
            }
            if (requiredCounts.any { it <= 0 }) {
                return reject()
            }
            return ManifestFile(
                url = url,
                sha256 = declaredSha,
                bytes = declaredBytes,
                // Per-file version when the manifest carries one,
                // otherwise the manifest's own version.
                version = fileVersion,
                qaCount = counts[0],
                notesCount = counts[1],
                booksCount = counts[2],
                duroodCount = counts[3]
            )
        }
        val starter = parseFile(KEY_STARTER)
        val books = parseFile(KEY_BOOKS)
        val durood = parseFile(KEY_DUROOD)
        return Manifest(version, starter, books, durood, rejected.toSet())
    }

    private fun httpGetText(url: String): String? {
        // Round 14 Area C (P2-3): monotonic total deadline —
        // elapsedRealtime never jumps with the wall clock.
        val deadlineElapsedMillis =
            android.os.SystemClock.elapsedRealtime() + MANIFEST_TOTAL_DEADLINE_MILLIS
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            // Round 15 Area C (P3-5): capped at the time LEFT
            // to the 15s total deadline, re-armed before every
            // blocking phase — a fresh 8s read window starting
            // near the deadline overshot it by ~8s.
            connectTimeout = remainingTimeoutMillis(
                deadlineElapsedMillis,
                android.os.SystemClock.elapsedRealtime(), 5_000
            )
            readTimeout = remainingTimeoutMillis(
                deadlineElapsedMillis,
                android.os.SystemClock.elapsedRealtime(), 8_000
            )
            instanceFollowRedirects = true
        }
        try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            if (android.os.SystemClock.elapsedRealtime() >= deadlineElapsedMillis) {
                return null
            }
            // Round 1 Area C: the manifest is a few hundred bytes; cap
            // the read so a wrong/hostile URL cannot stream forever.
            // Round 14 Area C (P2-3): and cap its DURATION — a
            // trickling server (a byte inside every read window)
            // held this loop indefinitely; past the deadline the
            // read aborts, the finally disconnects, and the
            // caller falls back to the on-phone data + retry.
            val bytes = connection.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    // Checked BEFORE the blocking read, which is
                    // capped at the remaining time (P3-5 above).
                    if (android.os.SystemClock.elapsedRealtime() >=
                        deadlineElapsedMillis
                    ) return null
                    connection.readTimeout = remainingTimeoutMillis(
                        deadlineElapsedMillis,
                        android.os.SystemClock.elapsedRealtime(), 8_000
                    )
                    val read = input.read(buffer)
                    if (read == -1) break
                    if (out.size() + read > MAX_MANIFEST_BYTES) return null
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
            return bytes.toString(Charsets.UTF_8)
        } finally {
            connection.disconnect()
        }
    }

    // RESUME RULE (owner spec 15:21): a download that dies halfway
    // resumes instead of restarting, and never stops permanently.
    // Progress lives in a part file (cacheDir/local-data-parts/),
    // keyed by file + version + SHA-256 prefix, so even a killed app
    // picks up where it stopped. Each attempt asks the server for
    // only the missing tail (HTTP Range); a server that ignores Range
    // answers 200 and the part restarts from 0. Up to 5 attempts in
    // one pass with a growing pause between them — if the net is still
    // down after that, the pass ends, the part file stays, and the
    // reconnect job (scheduleRetryIfIncomplete) + the 30-minute worker
    // + the next open retry from the same part file. Returns null
    // when the file is still incomplete after this pass.
    private suspend fun downloadResumable(
        context: Context,
        key: String,
        file: ManifestFile
    ): ByteArray? {
        val partFile = partFileFor(context, key, file)
        // Stale parts (old version/sha) are dropped once per pass in
        // syncNow, with both files' parts kept — never here, or a
        // half-finished starter part would die while the books file
        // downloads.
        var downloaded = if (partFile.exists()) partFile.length() else 0L
        if (downloaded > file.bytes) {
            partFile.delete()
            downloaded = 0
        }
        // Round 1 Area C: a COMPLETE part file (app killed after the
        // last byte, before import) must be verified and used as-is.
        // Before, it sent Range: bytes=<full>- , got 416, and DELETED
        // the complete file, restarting the whole download.
        if (downloaded == file.bytes.toLong() && downloaded > 0L) {
            val bytes = runCatching { partFile.readBytes() }.getOrNull()
            if (bytes != null && sha256Hex(bytes) == file.sha256.lowercase(Locale.ROOT)) {
                partFile.delete()
                return bytes
            }
            partFile.delete()
            downloaded = 0
        }
        // Round 1 Area C: one pass has a deadline, so a trickling
        // server cannot hold the sync (and its retry chain) forever;
        // the part file keeps progress for the next trigger.
        // Round 13 Area C (P3-6): monotonic deadline — the
        // wall clock can jump (NTP/user change) mid-download,
        // stretching the pass for hours or killing it at once.
        // elapsedRealtime never jumps.
        val deadlineElapsedMillis =
            android.os.SystemClock.elapsedRealtime() + DOWNLOAD_DEADLINE_MILLIS
        var attempt = 0
        while (attempt < MAX_DOWNLOAD_ATTEMPTS_PER_PASS &&
            android.os.SystemClock.elapsedRealtime() < deadlineElapsedMillis
        ) {
            attempt++
            // Round 16 Area C (P2-1): refresh the resume offset
            // from the part file at EVERY attempt. `downloaded`
            // was only set before the loop and after a clean
            // stream end — an attempt that wrote bytes and then
            // threw (net drop, deadline, oversize) left it stale,
            // so the retry asked Range from the OLD offset and
            // appended a duplicate/wrong tail onto the part
            // (206 start mismatch loop, or a poisoned part the
            // SHA check only caught at the end).
            downloaded = resumeOffset(
                partExists = partFile.exists(),
                partLength = if (partFile.exists()) partFile.length() else 0L,
                fileBytes = file.bytes.toLong()
            )
            if (downloaded == 0L && partFile.exists() &&
                partFile.length() > file.bytes
            ) {
                partFile.delete()
            }
            try {
                val connection = (URL(file.url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    // Round 16 Area C (P3-1): capped at the time
                    // LEFT to the pass deadline, re-armed before
                    // every blocking phase below. The fixed
                    // 60s read window starting near the deadline
                    // overshot the 3-minute pass by up to a
                    // minute (the deadline check ran only AFTER
                    // a read returned).
                    connectTimeout = remainingTimeoutMillis(
                        deadlineElapsedMillis,
                        android.os.SystemClock.elapsedRealtime(), 5_000
                    )
                    // A ~2 MB file on a slow connection needs longer
                    // than the 8s search budget — this runs in the
                    // background anyway.
                    readTimeout = remainingTimeoutMillis(
                        deadlineElapsedMillis,
                        android.os.SystemClock.elapsedRealtime(), 60_000
                    )
                    instanceFollowRedirects = true
                    if (downloaded > 0) setRequestProperty("Range", "bytes=$downloaded-")
                }
                try {
                    // P3-1: responseCode blocks on connect +
                    // headers — re-arm its read window first.
                    connection.readTimeout = remainingTimeoutMillis(
                        deadlineElapsedMillis,
                        android.os.SystemClock.elapsedRealtime(), 60_000
                    )
                    when (val code = connection.responseCode) {
                        HttpURLConnection.HTTP_PARTIAL -> {
                            // Round 11 Area C (P3-7): a 206 is only
                            // the tail we asked for when its
                            // Content-Range starts exactly at the
                            // part size. Any other start (or a
                            // missing/unparseable header) appended
                            // the wrong bytes onto the part — the
                            // SHA check caught it only after the
                            // whole file landed, wasting the pass.
                            // Clean restart instead: drop the part
                            // and let the next attempt fetch from 0.
                            val rangeStart = contentRangeStart(
                                connection.getHeaderField("Content-Range")
                            )
                            if (rangeStart != downloaded) {
                                Log.i(
                                    TAG,
                                    "File $key: 206 Content-Range start " +
                                        "$rangeStart != part $downloaded, restarting"
                                )
                                partFile.delete()
                                downloaded = 0
                                continue
                            }
                            // 206: the server honoured the Range —
                            // append the tail to the part file.
                        }
                        HttpURLConnection.HTTP_OK -> {
                            if (downloaded > 0) {
                                // The server ignored the Range and sent
                                // the whole file — restart from 0.
                                Log.i(TAG, "File $key: server ignored Range, restarting")
                                partFile.delete()
                                downloaded = 0
                            }
                        }
                        // 416 Range Not Satisfiable (no constant for
                        // it in HttpURLConnection): our Range is past
                        // the end (the file shrank, or the part is
                        // stale) — restart.
                        416 -> {
                            // Round 1 Area C: 416 on a complete part
                            // means "you already have it all" — verify
                            // and use it instead of deleting it.
                            if (partFile.exists() &&
                                partFile.length() == file.bytes.toLong()
                            ) {
                                val bytes = runCatching { partFile.readBytes() }.getOrNull()
                                if (bytes != null &&
                                    sha256Hex(bytes) == file.sha256.lowercase(Locale.ROOT)
                                ) {
                                    partFile.delete()
                                    return bytes
                                }
                            }
                            Log.i(TAG, "File $key: Range not satisfiable, restarting")
                            partFile.delete()
                            downloaded = 0
                            continue
                        }
                        else -> throw IllegalStateException("HTTP $code for ${file.url}")
                    }
                    // Round 1 Area C: stream with a hard size cap
                    // (never write past the manifest byte count) and
                    // the pass deadline — copyTo had neither, so a
                    // hostile/broken server could fill the cache.
                    FileOutputStream(partFile, /* append = */ downloaded > 0).use { out ->
                        connection.inputStream.use { input ->
                            val buffer = ByteArray(8192)
                            var total = downloaded
                            while (true) {
                                // P3-1: deadline checked BEFORE
                                // the blocking read, and that
                                // read is capped at the time
                                // left — a trickling server can
                                // no longer hold the pass a full
                                // 60s past its deadline.
                                if (android.os.SystemClock.elapsedRealtime() >= deadlineElapsedMillis) {
                                    throw IllegalStateException(
                                        "File $key download deadline exceeded"
                                    )
                                }
                                connection.readTimeout = remainingTimeoutMillis(
                                    deadlineElapsedMillis,
                                    android.os.SystemClock.elapsedRealtime(), 60_000
                                )
                                val read = input.read(buffer)
                                if (read == -1) break
                                if (total + read > file.bytes) {
                                    throw IllegalStateException(
                                        "File $key exceeds manifest size ${file.bytes}"
                                    )
                                }
                                out.write(buffer, 0, read)
                                total += read
                                val cur = _downloadProgress.value
                                if (cur.active) {
                                    _downloadProgress.value = cur.copy(
                                        label = downloadLabel(key),
                                        bytesDone = progressBaseBytes + total
                                    )
                                }
                            }
                        }
                    }
                    downloaded = partFile.length()
                } finally {
                    connection.disconnect()
                }
                if (downloaded == file.bytes.toLong()) {
                    val bytes = partFile.readBytes()
                    if (sha256Hex(bytes) == file.sha256.lowercase(Locale.ROOT)) {
                        partFile.delete()
                        return bytes
                    }
                    // Complete but corrupt — the part is poisoned,
                    // restart it from 0 on the next attempt.
                    Log.w(TAG, "File $key complete but SHA-256 mismatch, restarting")
                    partFile.delete()
                    downloaded = 0
                } else if (downloaded > file.bytes) {
                    partFile.delete()
                    downloaded = 0
                } else {
                    // The stream ended short without an error (the net
                    // dropped cleanly) — the next attempt resumes
                    // from the part file.
                    Log.i(TAG, "File $key short: $downloaded/${file.bytes}, will resume")
                }
            } catch (e: CancellationException) {
                // Round 4 Area C (P3): a cancelled download stops —
                // it does not burn the remaining attempts.
                throw e
            } catch (e: Exception) {
                // The net dropped mid-download (or the server failed) —
                // the part file keeps what arrived; the next attempt
                // resumes from it. P2-1: refresh the offset NOW
                // too, so the log/final state never reports the
                // stale pre-attempt value.
                downloaded = resumeOffset(
                    partExists = partFile.exists(),
                    partLength = if (partFile.exists()) partFile.length() else 0L,
                    fileBytes = file.bytes.toLong()
                )
                Log.w(TAG, "File $key download attempt $attempt failed", e)
            }
            if (attempt < MAX_DOWNLOAD_ATTEMPTS_PER_PASS) {
                // P3-1: the retry pause never crosses the pass
                // deadline either.
                val remaining = deadlineElapsedMillis -
                    android.os.SystemClock.elapsedRealtime()
                if (remaining > 0L) {
                    delay(minOf(DOWNLOAD_RETRY_DELAY_MILLIS * attempt, remaining))
                }
            }
        }
        Log.w(TAG, "File $key still incomplete after $MAX_DOWNLOAD_ATTEMPTS_PER_PASS attempts ($downloaded/${file.bytes}) — will resume on the next trigger")
        return null
    }

    /**
     * Round 16 Area C (P2-1): the resume offset for the next
     * attempt, read fresh from the part file. A missing part
     * resumes from 0; an over-long part (stale/shrunk file)
     * also restarts from 0 (the caller deletes it); anything
     * in between — including a complete part, which the 416
     * branch then verifies — resumes exactly there.
     */
    internal fun resumeOffset(
        partExists: Boolean,
        partLength: Long,
        fileBytes: Long
    ): Long = when {
        !partExists -> 0L
        partLength < 0L || partLength > fileBytes -> 0L
        else -> partLength
    }

    // Round 11 Area C (P3-7): the start offset of a 206
    // Content-Range header ("bytes 123-456/789", end/total may
    // be "*"), or null when the header is missing, malformed,
    // or self-contradictory (end before start). The resumable
    // download appends only when this equals the part size.
    internal fun contentRangeStart(header: String?): Long? {
        val match = header?.trim()?.let {
            Regex("(?i)bytes\\s+(\\d+)-(\\d+|\\*)/(\\d+|\\*)")
                .matchEntire(it)
        } ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull()
        if (end != null && end < start) return null
        return start
    }

    private fun partFileFor(context: Context, key: String, file: ManifestFile): File {
        val dir = File(context.cacheDir, "local-data-parts").apply { mkdirs() }
        val shaPrefix = file.sha256.take(8).ifBlank { "v${file.version}" }
        return File(dir, "local-data-$key-v${file.version}-$shaPrefix.part")
    }

    private fun cleanStaleParts(context: Context, keep: List<File>) {
        runCatching {
            val dir = File(context.cacheDir, "local-data-parts")
            dir.listFiles()
                ?.filter { it.name.startsWith("local-data-") && it !in keep }
                ?.forEach { it.delete() }
        }
    }

    // (An `object` cannot hold a companion — these live on the
    // object itself.)
    private const val MAX_DOWNLOAD_ATTEMPTS_PER_PASS = 5
    private const val DOWNLOAD_RETRY_DELAY_MILLIS = 2_000L

    private fun gunzipToString(gzBytes: ByteArray): String {
        // Round 1 Area C: cap the decompressed size (zip-bomb guard);
        // a real starter is well under this.
        GZIPInputStream(ByteArrayInputStream(gzBytes)).use { gzip ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var read: Int
            while (gzip.read(buffer).also { read = it } != -1) {
                // Round 38 Area C (minor): a zero read
                // with a non-empty buffer never advances
                // — spinning on it held the sync forever.
                // It is a corrupt stream; reject the file
                // (the old data stays), never loop.
                if (read == 0) {
                    throw IllegalStateException(
                        "Decompressed data file read stalled"
                    )
                }
                if (out.size() + read > MAX_DECOMPRESSED_BYTES) {
                    throw IllegalStateException("Decompressed data file too large")
                }
                out.write(buffer, 0, read)
            }
            return out.toByteArray().toString(Charsets.UTF_8)
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    internal fun parseQaArray(array: JSONArray?): List<LocalQaEntity> {
        if (array == null) return emptyList()
        // Round 39 Area C (F9): absolute row cap at the
        // parse entry too — an over-cap array rejects
        // whole (the count check then refuses the
        // file) instead of materializing every row.
        if (array.length() > MAX_IMPORT_ROWS) return emptyList()
        val out = ArrayList<LocalQaEntity>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            // Round 1 Area C: a blank-id row can never be searched or
            // opened; dropping it makes the manifest count check
            // reject the file instead of importing a dead row.
            // Round 30 Area C (P3): id trimmed (see
            // parseDuroodArray); blank-after-trim drops.
            // Round 38 Area C (NEW-6): core fields are
            // read once and bounded before anything
            // derives from them (see the policy at
            // MAX_IMPORT_ID_CHARS): id/title/question/
            // answer/reference/durood text over bound
            // rejects the row; optional fields drop
            // whole to blank. Nothing truncates.
            val qaId = boundedImportId(
                obj.strOr("id", "")
            ) ?: continue
            val question = obj.strOr("question", "")
            val answer = obj.strOr("answer", "")
            val answerEn = obj.strOr("answerEn", "")
            val answerAr = obj.strOr("answerAr", "")
            val questionEn = obj.strOr("questionEn", "")
            val questionAr = obj.strOr("questionAr", "")
            val questionUr = obj.strOr("questionUr", "")
            val title = obj.strOr("title", "")
            val titleEn = obj.strOr("titleEn", "")
            val titleAr = obj.strOr("titleAr", "")
            val reference = obj.strOr("reference", "")
            val referenceEn = obj.strOr("referenceEn", "")
            val referenceAr = obj.strOr("referenceAr", "")
            val duroodTextAr = obj.strOr("duroodTextAr", "")
            if (question.length > MAX_IMPORT_TITLE_CHARS ||
                questionEn.length > MAX_IMPORT_TITLE_CHARS ||
                questionAr.length > MAX_IMPORT_TITLE_CHARS ||
                questionUr.length > MAX_IMPORT_TITLE_CHARS ||
                title.length > MAX_IMPORT_TITLE_CHARS ||
                titleEn.length > MAX_IMPORT_TITLE_CHARS ||
                titleAr.length > MAX_IMPORT_TITLE_CHARS ||
                answer.length > MAX_IMPORT_ANSWER_CHARS ||
                answerEn.length > MAX_IMPORT_ANSWER_CHARS ||
                answerAr.length > MAX_IMPORT_ANSWER_CHARS ||
                duroodTextAr.length > MAX_IMPORT_ANSWER_CHARS ||
                reference.length > MAX_IMPORT_REFERENCE_CHARS ||
                referenceEn.length > MAX_IMPORT_REFERENCE_CHARS ||
                referenceAr.length > MAX_IMPORT_REFERENCE_CHARS
            ) continue
            // Round 42 Area C (F4): blank-core rows
            // reject — no question/title or no answer
            // in any language is a dead row.
            val hasQuestion = listOf(
                question, questionUr, questionEn,
                questionAr, title, titleEn, titleAr
            ).any { it.isNotBlank() }
            val hasAnswer = listOf(
                answer, answerEn, answerAr, duroodTextAr
            ).any { it.isNotBlank() }
            if (!hasQuestion || !hasAnswer) continue
            val qaKeywords = stringList(
                obj.optJSONArray("keywords")
            )
            // Round 24 Area C (P2): derived ONCE (the JSON and
            // the fetch text can never drift) and the Arabic
            // title/question are derivation sources — excluded
            // before, so Arabic questions found nothing offline.
            // Rows already on the phone gain these fetch words
            // on the next data-file import refresh; the read
            // side (LocalQaEntity.toQaEntry) scores them now.
            val qaNorm = derivedNormFor(
                obj,
                listOf(
                    title, question, titleEn, questionEn,
                    questionUr, titleAr, questionAr
                ),
                qaKeywords
            )
            out.add(
                LocalQaEntity(
                    id = qaId,
                    // Round 66 Area C (P3): scorer/topic drop
                    // blank question/answer, so an Urdu/English-
                    // only row accepted here was unfindable.
                    // Fall back to the first non-blank variant.
                    question = question.ifBlank {
                        listOf(questionUr, questionEn, questionAr, title, titleEn, titleAr)
                            .firstOrNull { it.isNotBlank() } ?: ""
                    },
                    answer = answer.ifBlank {
                        listOf(answerEn, answerAr, duroodTextAr)
                            .firstOrNull { it.isNotBlank() } ?: ""
                    },
                    answerEn = answerEn,
                    answerAr = answerAr,
                    questionEn = questionEn,
                    questionAr = questionAr,
                    questionUr = questionUr,
                    referenceEn = referenceEn,
                    referenceAr = referenceAr,
                    title = title,
                    titleEn = titleEn,
                    titleAr = titleAr,
                    // Round 31 Area C (P4): trimmed at
                    // import like category — a padded book
                    // name missed exact book/topic matches.
                    // Round 38 Area C (NEW-6): optional
                    // fields drop whole over the short
                    // bound (bookName/category/label) or
                    // the id bound (linked id).
                    bookName = boundedOptionalField(
                        obj.strOr("bookName", "")
                    ),
                    reference = reference,
                    // Round 3 Area C: trim — " Durood " /
                    // "Madani Muzakra " variants broke
                    // category equality (readiness counts,
                    // durood preservation).
                    category = canonicalImportCategory(
                        obj.strOr("category", "")
                    ),
                    duroodTextAr = duroodTextAr,
                    // Round 31 Area C (P4): an id is trimmed
                    // like every other identity field — a
                    // padded linked id missed the exact
                    // getById lookup and the Durood button
                    // opened nothing.
                    linkedDuroodId = boundedOptionalField(
                        obj.strOr("linkedDuroodId", ""),
                        MAX_IMPORT_ID_CHARS
                    ),
                    linkedDuroodLabel = boundedOptionalField(
                        obj.strOr("linkedDuroodLabel", "")
                    ),
                    bookDownloadUrl = boundedDataUrl(
                        obj.strOr("bookDownloadUrl", "")
                    ),
                    bookPageUrl = boundedDataUrl(
                        obj.strOr("bookPageUrl", "")
                    ),
                    // Round 17 Area C (P3): see parseDuroodArray.
                    keywordsNormJson = org.json.JSONArray(qaNorm).toString(),
                    keywordsNormText = com.example.data.local.keywordsToText(
                        qaNorm, MAX_KEYWORDS_NORM
                    ),
                    keywordsJson = org.json.JSONArray(
                        qaKeywords
                    ).toString(),
                    keywordsText = com.example.data.local.keywordsToText(
                        qaKeywords
                    ),
                    active = parseActiveFlag(obj)
                )
            )
        }
        return out
    }

    internal fun parseBookArray(array: JSONArray?): List<LocalBookEntity> {
        if (array == null) return emptyList()
        // Round 39 Area C (F9): absolute row cap at the
        // parse entry too — an over-cap array rejects
        // whole (the count check then refuses the
        // file) instead of materializing every row.
        if (array.length() > MAX_IMPORT_ROWS) return emptyList()
        val out = ArrayList<LocalBookEntity>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            // Round 30 Area C (P3): id/docId trimmed (see
            // parseDuroodArray); blank-after-trim drops.
            // Round 38 Area C (NEW-6): id/title over
            // bound rejects the row; optional fields
            // drop whole to blank/default (see the
            // policy at MAX_IMPORT_ID_CHARS).
            val bookId = boundedImportId(
                obj.strOr("docId", "")
            ) ?: boundedImportId(obj.strOr("id", ""))
                ?: continue
            val title = obj.strOr("title", "")
            // F4: blank book title rejects the row.
            if (title.isBlank() ||
                title.length > MAX_IMPORT_TITLE_CHARS
            ) {
                continue
            }
            val keywords = stringList(obj.optJSONArray("keywords"))
            out.add(
                LocalBookEntity(
                    // Firestore mode writes docId; the dumps carry
                    // docId too — fall back to "id" just in case.
                    id = bookId,
                    title = title,
                    // Round 3 Area C: normalize type — "Notes" /
                    // " notes " rows were invisible to the exact
                    // type='notes' readiness/merge queries.
                    type = canonicalImportType(
                        obj.strOr("type", "book")
                    ),
                    // Round 12 Area C (P3-3): normalize source /
                    // language like type — " DawatEIslami " /
                    // " UR " rows missed the exact
                    // source/language comparisons downstream.
                    source = boundedEnumField(
                        obj.strOr("source", "drive"), "drive"
                    ),
                    driveUrl = boundedDataUrl(obj.strOr("driveUrl", "")),
                    downloadUrl = boundedDataUrl(
                        obj.strOr("downloadUrl", "")
                    ),
                    coverUrl = boundedDataUrl(obj.strOr("coverUrl", "")),
                    // Round 31 Area C (P4): bookName/topic
                    // trimmed at import — padded values
                    // missed exact name/topic matches and
                    // rendered padded on the card.
                    bookName = boundedOptionalField(
                        obj.strOr("bookName", "")
                    ),
                    topic = boundedOptionalField(
                        obj.strOr("topic", "")
                    ),
                    // Round 13 Area C (P3-1): trim darja at
                    // import like type/source/language — a
                    // padded darja missed the equality fetch.
                    darja = canonicalImportDarja(
                        obj.strOr("darja", "")
                    ),
                    // Round 38 Area C (NEW-6): a mega
                    // volume label never reaches the
                    // volume regexes — over the short
                    // bound it is no volume at all.
                    volume = obj.strOrNull("volume")
                        ?.takeIf {
                            it.length <=
                                MAX_IMPORT_SHORT_FIELD_CHARS
                        }?.let { normalizeBookVolume(it) },
                    // Fix 322 Step 12: a bare 4-digit calendar year
                    // ("2022", 157 books in v12) is not a course year —
                    // it used to land in the course-year slot of the
                    // BookCard subtitle ("2022 • Book"). Course years
                    // are words ("Second year", "General"), never bare
                    // digits, so drop pure 4-digit years at import.
                    // Round 31 Area C (P4): year/yearUr/
                    // audience trimmed (blank reads absent)
                    // — a padded " 2022 " slipped the
                    // 4-digit course-year drop (length 6),
                    // a padded audience missed the exact
                    // boys/girls equality, a padded yearUr
                    // missed the darja label equality.
                    year = boundedOptionalField(
                        obj.strOr("year", "")
                    ).takeIf { it.isNotEmpty() }
                        ?.takeIf {
                            !(it.length == 4 &&
                                it.all { c -> c.isDigit() })
                        },
                    yearUr = boundedOptionalField(
                        obj.strOr("yearUr", "")
                    ).takeIf { it.isNotEmpty() },
                    audience = canonicalImportAudience(
                        obj.strOr("audience", "")
                    ),
                    language = canonicalImportLanguage(
                        obj.strOr("language", "ur")
                    ),
                    // Round 14 Area C (P3-5): bounded at import —
                    // negative/Infinity/mega sizes rendered raw
                    // ("Infinity MB") on the book card.
                    sizeBytes = clampBookSizeBytes(obj.optLong("sizeBytes", 0L)),
                    sizeMB = clampBookSizeMB(obj.optDouble("sizeMB", 0.0)),
                    keywordsJson = org.json.JSONArray(
                        keywords
                    ).toString(),
                    keywordsText = com.example.data.local.keywordsToText(keywords),
                    active = parseActiveFlag(obj),
                    createdAtMillis = parseCreatedAtMillis(obj)
                )
            )
        }
        return out
    }

    // Firestore createdAt arrives as {"seconds": N, "nanoseconds": M}
    // (Admin SDK Timestamp JSON), or a plain millis number; the dumps
    // carry none at all (0). The darja branch orders by this, newest
    // first — 0 just means "no date" (insertion order).
    // Round 14 Area C (P3-5): every created stamp is clamped
    // to the sane window (out-of-window = 0, "no date") and
    // seconds are bounded BEFORE the *1000 (a mega seconds
    // value overflowed Long and wrapped into a sort-pinning
    // or negative stamp). A numeric createdAt in epoch
    // SECONDS (10 digits, the Firestore shape) converts;
    // createdAtMillis is millis by name and never converts.
    internal fun parseCreatedAtMillis(obj: JSONObject): Long {
        // Round 53 Area C (F14): every
        // createdAt shape a producer writes
        // parses, bounded, so darja order
        // (newest first) is preserved —
        // {_seconds,_nanoseconds} beside
        // {seconds,nanoseconds}, an ISO
        // string, and a numeric string
        // (seconds or millis by magnitude,
        // like the numeric form) all read
        // 0 ("no date") and sank behind
        // dated rows. createdAtMillis is
        // millis by name and never converts;
        // its numeric-string form parses
        // too. A plus-signed string is no
        // stamp (the shared judge rule).
        // Round 54 Area C (F13): first-VALID
        // alias wins — a garbage / 0 / out-
        // of-window createdAtMillis no
        // longer shadows a real createdAt
        // (and seconds/_seconds likewise);
        // a fractional Number rejects
        // exactly like its string twin;
        // {timestampValue: ...} unwraps;
        // {seconds, nanos} reads.
        fun numericValue(raw: Any?): Long? =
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
                is String -> {
                    // Round 57 Area C (F4):
                    // an Nd-digit string
                    // (۱۷۶۷… / १७६७…) folds
                    // like its ASCII twin.
                    val clean = buildString(
                        raw.length
                    ) {
                        var idx = 0
                        val trimmed = raw.trim()
                        while (idx < trimmed.length) {
                            val cp = Character
                                .codePointAt(
                                    trimmed, idx
                                )
                            idx += Character
                                .charCount(cp)
                            if (Character.getType(
                                    cp
                                ) == Character
                                    .DECIMAL_DIGIT_NUMBER
                                    .toInt()
                            ) {
                                append(
                                    '0' + Character
                                        .digit(cp, 10)
                                )
                            } else {
                                appendCodePoint(cp)
                            }
                        }
                    }
                    if (clean.length > 64 ||
                        clean.startsWith("+") ||
                        clean.startsWith("\uFF0B")
                    ) {
                        null
                    } else {
                        clean.toLongOrNull()
                            ?: clean.toDoubleOrNull()
                                ?.takeIf {
                                    it.isFinite() &&
                                        it % 1.0 == 0.0
                                }?.toLong()
                    }
                }
                else -> null
            }
        fun secondsMillis(
            seconds: Long?,
            nanos: Long?
        ): Long {
            if (seconds == null || seconds <= 0L) {
                return 0L
            }
            // Round 55 Area C (F4): mega
            // seconds REJECT, never saturate
            // to the window edge — a saturated
            // 2100 stamp shadowed the real
            // alias behind it. Out-of-window
            // is 0, so the alias wins.
            if (seconds >
                com.example.data.local
                    .MAX_BOOK_CREATED_AT_MILLIS / 1000L
            ) {
                return 0L
            }
            val boundedSeconds = seconds
            val nanosMillis = (nanos ?: 0L)
                .coerceIn(0L, 999_999_999L) /
                1_000_000L
            return clampBookCreatedAtMillis(
                boundedSeconds * 1000L + nanosMillis
            )
        }
        fun valueMillis(
            raw: Any?,
            millisByName: Boolean,
            depth: Int
        ): Long {
            numericValue(raw)?.let { value ->
                val millis = if (!millisByName &&
                    value in
                    1_000_000_000L..9_999_999_999L
                ) {
                    value * 1000L
                } else {
                    value
                }
                return clampBookCreatedAtMillis(millis)
            }
            if (raw is JSONObject) {
                // Round 56 Area C (F4): a
                // seconds/nanos value may
                // itself be a REST wrapper
                // ({seconds: {integerValue:
                // "..."}} inside mapValue
                // fields) — unwrap one level.
                fun wrappedNumeric(
                    value: Any?
                ): Long? = numericValue(value)
                    ?: (value as? JSONObject)?.let {
                        numericValue(
                            it.opt("integerValue")
                        ) ?: numericValue(
                            it.opt("doubleValue")
                        ) ?: numericValue(
                            // Round 57 Area C
                            // (F4): mapValue
                            // fields seconds as
                            // {stringValue: "..."}
                            // reads too.
                            it.opt("stringValue")
                        )
                    }
                val nanos = listOf(
                    "nanoseconds", "_nanoseconds",
                    "nanos",
                    // Round 57 Area C (F4):
                    // {sec, nsec} nested form.
                    "nsec",
                    // Round 58 Area C (F7):
                    // nano / nanosecond twins.
                    "nano", "nanosecond"
                ).firstNotNullOfOrNull { key ->
                    wrappedNumeric(raw.opt(key))
                        ?.takeIf {
                            it in 0L..999_999_999L
                        }
                }
                for (key in listOf(
                    "seconds", "_seconds",
                    // Round 57 Area C (F4).
                    "sec",
                    // Round 58 Area C (F7):
                    // epochSeconds / unix /
                    // epoch / timestampSeconds
                    // are seconds by name.
                    "epochSeconds",
                    "epoch_seconds", "unix",
                    "epoch", "timestampSeconds",
                    // Round 59 Area C (F7):
                    // unixSeconds / epoch_sec
                    // are seconds by name.
                    "unixSeconds", "epoch_sec",
                    "unix_seconds",
                    // Round 62 Area C (F7):
                    // timestamp_seconds is
                    // seconds by name.
                    "timestamp_seconds"
                )) {
                    val parsed = secondsMillis(
                        wrappedNumeric(raw.opt(key)),
                        nanos
                    )
                    if (parsed > 0L) return parsed
                }
                // Round 59 Area C (F7): a
                // nested {micros: ...} /
                // {microseconds: ...} is
                // microseconds by name.
                for (key in listOf(
                    "micros", "microseconds",
                    "epochMicros",
                    "timestampMicros",
                    // Round 60 Area C (F7):
                    // epoch_micros /
                    // timestamp_micros snake.
                    "epoch_micros",
                    "timestamp_micros",
                    // Round 62 Area C (F7):
                    // unixMicros / unix_micros
                    // are microseconds by
                    // name.
                    "unixMicros", "unix_micros"
                )) {
                    val micros =
                        wrappedNumeric(raw.opt(key))
                    if (micros != null &&
                        micros > 0L
                    ) {
                        val parsed =
                            clampBookCreatedAtMillis(
                                micros / 1_000L
                            )
                        if (parsed > 0L) {
                            return parsed
                        }
                    }
                }
                // Round 61 Area C (F7): a
                // nested {epoch_nanos: ...} /
                // {timestamp_nanos: ...} /
                // {unix_nanos: ...} is
                // nanoseconds by name (camel
                // twins too).
                for (key in listOf(
                    "epoch_nanos",
                    "timestamp_nanos",
                    "unix_nanos", "epochNanos",
                    "timestampNanos",
                    "unixNanos"
                )) {
                    val nanosValue =
                        wrappedNumeric(raw.opt(key))
                    if (nanosValue != null &&
                        nanosValue > 0L
                    ) {
                        val parsed =
                            clampBookCreatedAtMillis(
                                nanosValue /
                                    1_000_000L
                            )
                        if (parsed > 0L) {
                            return parsed
                        }
                    }
                }
                // Round 57 Area C (F4): a
                // nested {millis: ...} /
                // {epochMillis: ...} is
                // millis by name, like the
                // top-level aliases.
                if (depth < 2) {
                    for (key in listOf(
                        "millis", "epochMillis",
                        "epoch_millis",
                        "createdMillis",
                        "createdAtMillis",
                        // Round 58 Area C (F7):
                        // milliseconds / ms /
                        // epochMs / timeMillis
                        // are millis by name.
                        "milliseconds", "ms",
                        "epochMs", "timeMillis",
                        // Round 60 Area C (F7):
                        // unix_millis nested.
                        "unix_millis", "unixMillis"
                    )) {
                        if (raw.has(key) &&
                            !raw.isNull(key)
                        ) {
                            val parsed = valueMillis(
                                raw.opt(key), true,
                                depth + 1
                            )
                            if (parsed > 0L) {
                                return parsed
                            }
                        }
                    }
                }
                // Round 56 Area C (F4): the
                // Firestore REST mapValue
                // shape — {mapValue: {fields:
                // {seconds: {integerValue:
                // "..."}}}} reads like the
                // plain {seconds: ...}.
                if (depth < 2) {
                    val fields = raw
                        .optJSONObject("mapValue")
                        ?.optJSONObject("fields")
                    if (fields != null) {
                        val parsed = valueMillis(
                            fields, millisByName,
                            depth + 1
                        )
                        if (parsed > 0L) {
                            return parsed
                        }
                    }
                }
                // Round 55 Area C (F4): the
                // Firestore REST wrappers
                // {integerValue: "..."} /
                // {stringValue: "..."} unwrap
                // like {timestampValue: ...}.
                if (depth < 2) {
                    for (wrapper in listOf(
                        "timestampValue",
                        "integerValue", "stringValue",
                        // Round 56 Area C (F4):
                        // {doubleValue: ...} and
                        // the Mongo {$date: ...}
                        // wrappers unwrap too.
                        "doubleValue", "\$date",
                        "\$numberLong",
                        // Round 59 Area C (F7):
                        // the Mongo $numberInt /
                        // $numberDouble wrappers.
                        "\$numberInt",
                        "\$numberDouble",
                        // Round 60 Area C (F7):
                        // the $timestamp wrapper.
                        "\$timestamp"
                    )) {
                        if (raw.has(wrapper) &&
                            !raw.isNull(wrapper)
                        ) {
                            val unwrapped =
                                valueMillis(
                                    raw.opt(wrapper),
                                    millisByName,
                                    depth + 1
                                )
                            if (unwrapped > 0L) {
                                return unwrapped
                            }
                        }
                    }
                }
                return 0L
            }
            if (raw is String) {
                val clean = raw.trim()
                if (clean.length > 64) return 0L
                val isoText = if (clean.length > 10 &&
                    clean[10] == ' '
                ) {
                    clean.replaceRange(10, 11, "T")
                } else {
                    clean
                }
                val parsed = runCatching {
                    java.time.Instant.parse(isoText)
                        .toEpochMilli()
                }.getOrNull() ?: runCatching {
                    java.time.OffsetDateTime.parse(isoText)
                        .toInstant().toEpochMilli()
                }.getOrNull() ?: runCatching {
                    java.time.LocalDateTime.parse(isoText)
                        .atZone(
                            java.time.ZoneId.systemDefault()
                        ).toInstant().toEpochMilli()
                }.getOrNull() ?: runCatching {
                    java.time.LocalDate.parse(clean)
                        .atStartOfDay(
                            java.time.ZoneId.systemDefault()
                        ).toInstant().toEpochMilli()
                }.getOrNull() ?: return 0L
                return clampBookCreatedAtMillis(parsed)
            }
            return 0L
        }
        for ((key, millisByName) in listOf(
            "createdAtMillis" to true,
            // Round 56 Area C (F4):
            // created_at_millis / epochMillis
            // are millis by name;
            // creationTime / $date judge by
            // magnitude like createdAt.
            "created_at_millis" to true,
            "epochMillis" to true,
            // Round 57 Area C (F4):
            // epoch_millis / createdMillis
            // millis by name; creation_time
            // / created_time / dateCreated /
            // insertedAt / addedAt judge by
            // magnitude like createdAt.
            "epoch_millis" to true,
            "createdMillis" to true,
            // Round 59 Area C (F7):
            // timestampMs / timeMs are
            // millis by name.
            "timestampMs" to true,
            "timeMs" to true,
            // Round 64 Area C (F5):
            // timestamp_ms / time_ms /
            // created_millis are millis
            // by name (kebab twins too).
            "timestamp_ms" to true,
            "timestamp-ms" to true,
            "time_ms" to true,
            "time-ms" to true,
            "created_millis" to true,
            "created-millis" to true,
            "createdAt" to false,
            "creation_time" to false,
            "created_time" to false,
            "dateCreated" to false,
            "insertedAt" to false,
            "inserted_at" to false,
            "addedAt" to false,
            "added_at" to false,
            // Round 55 Area C (F4): the
            // snake_case top-level alias.
            "created_at" to false,
            "creationTime" to false,
            "\$date" to false,
            // Round 58 Area C (F7): kebab
            // created-at (magnitude) beside
            // epoch-millis / created-at-
            // millis (millis by name), and
            // publishedAt / uploadedAt /
            // importedAt / createdOn /
            // dateAdded / timestamp / date /
            // time judge by magnitude like
            // createdAt. First VALID alias
            // still wins, so a generic date
            // never shadows a real stamp
            // above it.
            "created-at" to false,
            "epoch-millis" to true,
            "created-at-millis" to true,
            "publishedAt" to false,
            "published_at" to false,
            "uploadedAt" to false,
            "uploaded_at" to false,
            "importedAt" to false,
            "imported_at" to false,
            "createdOn" to false,
            "dateAdded" to false,
            "date_added" to false,
            // Round 59 Area C (F7):
            // editedAt / creationDate /
            // createdDate / date_created /
            // unixTime / epochTime judge
            // by magnitude, above the
            // generic timestamp/date/time.
            "editedAt" to false,
            "edited_at" to false,
            "creationDate" to false,
            "creation_date" to false,
            "createdDate" to false,
            "created_date" to false,
            "date_created" to false,
            "unixTime" to false,
            "unix_time" to false,
            "epochTime" to false,
            "epoch_time" to false,
            // Round 60 Area C (F7):
            // postedAt / releasedAt /
            // issuedAt / authoredAt /
            // writtenAt / generatedAt /
            // savedAt / recordedAt /
            // firstSeenAt judge by
            // magnitude (snake twins too).
            "postedAt" to false,
            "posted_at" to false,
            "releasedAt" to false,
            "released_at" to false,
            "issuedAt" to false,
            "issued_at" to false,
            "authoredAt" to false,
            "authored_at" to false,
            "writtenAt" to false,
            "written_at" to false,
            "generatedAt" to false,
            "generated_at" to false,
            "savedAt" to false,
            "saved_at" to false,
            "recordedAt" to false,
            "recorded_at" to false,
            "firstSeenAt" to false,
            "first_seen_at" to false,
            // Round 61 Area C (F7):
            // submittedAt / originatedAt /
            // timeCreated judge by
            // magnitude (snake twins too).
            "submittedAt" to false,
            "submitted_at" to false,
            "originatedAt" to false,
            "originated_at" to false,
            "timeCreated" to false,
            "time_created" to false,
            // Round 62 Area C (F7):
            // createdTime judges by
            // magnitude (kebab twin too;
            // created_time already read).
            "createdTime" to false,
            "created-time" to false,
            // Round 63 Area C (F7): the
            // kebab twins of the created
            // aliases (published-at and
            // kin) judge by magnitude
            // like their camel/snake
            // forms.
            "inserted-at" to false,
            "added-at" to false,
            "creation-time" to false,
            "uploaded-at" to false,
            "imported-at" to false,
            "created-on" to false,
            "date-created" to false,
            "unix-time" to false,
            "epoch-time" to false,
            "posted-at" to false,
            "released-at" to false,
            "issued-at" to false,
            "authored-at" to false,
            "written-at" to false,
            "generated-at" to false,
            "saved-at" to false,
            "recorded-at" to false,
            "first-seen-at" to false,
            "submitted-at" to false,
            "originated-at" to false,
            "time-created" to false,
            "published-at" to false,
            // Round 64 Area C (F5):
            // edited-at / creation-date /
            // created-date / date-added
            // judge by magnitude like
            // their camel/snake forms.
            "edited-at" to false,
            "creation-date" to false,
            "created-date" to false,
            "date-added" to false,
            "timestamp" to false,
            "date" to false,
            "time" to false
        )) {
            if (obj.has(key) && !obj.isNull(key)) {
                val parsed = valueMillis(
                    obj.opt(key), millisByName, 0
                )
                if (parsed > 0L) return parsed
            }
        }
        return 0L
    }

    // Round 14 Area C (P3-3 twin): a malformed active flag
    // fails CLOSED. optBoolean read "false" / 0 / "paused" as
    // the default (true), so an inactive row imported active.
    // Missing/null keeps the legacy active meaning; only a
    // recognised true form is active.
    internal fun parseActiveFlag(obj: JSONObject): Boolean {
        // Round 42 Area C (F4): isActive/enabled/
        // deleted/status read like active.
        fun flagValue(key: String): Boolean? {
            if (!obj.has(key) || obj.isNull(key)) {
                return null
            }
            return when (val raw = obj.opt(key)) {
                is Boolean -> raw
                is Number -> raw.toDouble() == 1.0
                is String -> when (
                    // Round 63 Area C (F7):
                    // dash/space forms
                    // normalise like the
                    // status judge
                    // (in-operation /
                    // on air read true).
                    raw.trim().lowercase(Locale.ROOT)
                        .replace('-', '_')
                        .replace(' ', '_')
                ) {
                    "true", "1", "yes", "on",
                    "active", "enabled",
                    // Round 58 Area C (F7):
                    // y / t / enable / show /
                    // visible read true.
                    "y", "t", "enable", "show",
                    "visible",
                    // Round 59 Area C (F7):
                    // ok / online / public /
                    // live (and the status
                    // kin) read true.
                    "ok", "online", "public",
                    "live", "available",
                    "open", "ready",
                    "confirmed",
                    "verified",
                    // Round 60 Area C (F7):
                    // current / operational /
                    // running / valid /
                    // allowed / shown /
                    // displayed / listed.
                    "current", "operational",
                    "running", "valid",
                    "allowed", "shown",
                    "displayed", "listed",
                    // Round 61 Area C (F7):
                    // in_service / in_effect /
                    // serving / healthy /
                    // nominal read true.
                    "in_service", "in_effect",
                    "serving", "healthy",
                    "nominal",
                    // Round 62 Area C (F7):
                    // in_operation / on_air /
                    // functioning read true.
                    "in_operation", "on_air",
                    "functioning",
                    // Round 63 Area C (F7):
                    // published / approved
                    // flag values read true
                    // like the status kin.
                    "published",
                    "approved",
                    // Round 64 Area C (F5):
                    // released / issued /
                    // posted / accepted flag
                    // values read true like
                    // the status kin.
                    "released", "issued",
                    "posted", "accepted" -> true
                    "false", "0", "no", "off",
                    "inactive", "disabled",
                    "paused",
                    // Round 58 Area C (F7):
                    // n / f / disable / hide /
                    // hidden read false.
                    "n", "f", "disable", "hide",
                    "hidden",
                    // Round 60 Area C (F7):
                    // blocked / banned /
                    // locked / muted / shelved /
                    // parked / suppressed /
                    // retired / deprecated /
                    // obsolete / stopped /
                    // halted / terminated /
                    // trashed read false.
                    "blocked", "banned",
                    "locked", "muted",
                    "shelved", "parked",
                    "suppressed", "retired",
                    "deprecated", "obsolete",
                    "stopped", "halted",
                    "terminated",
                    "trashed",
                    // Round 63 Area C (F7):
                    // removed / draft /
                    // offline / archived
                    // flag values read
                    // false.
                    "removed", "draft",
                    "offline",
                    "archived",
                    // Round 64 Area C (F5):
                    // expired / revoked /
                    // suspended / frozen /
                    // void flag values read
                    // false like the status
                    // kin.
                    "expired", "revoked",
                    "suspended", "frozen",
                    "void" -> false
                    else -> false
                }
                else -> false
            }
        }
        if (flagValue("deleted") == true ||
            flagValue("isDeleted") == true ||
            flagValue("is_deleted") == true
        ) return false
        // Round 58 Area C (F7): inverse
        // keys — disabled / hidden true
        // imports inactive (a hidden row
        // imported active before). A
        // malformed inverse value fails
        // closed too: flagValue reads an
        // unrecognised string as false,
        // which inverted would read
        // active, so presence with no
        // recognised false form is judged
        // here directly.
        for (key in listOf(
            "disabled", "hidden",
            // Round 59 Area C (F7):
            // isHidden / isDisabled and
            // snake twins invert too.
            "isHidden", "is_hidden",
            "isDisabled", "is_disabled",
            // Round 60 Area C (F7):
            // blocked / isBlocked /
            // banned / isLocked /
            // suppressed invert too.
            "blocked", "isBlocked",
            "is_blocked", "banned",
            "isLocked", "is_locked",
            "suppressed", "isSuppressed",
            "is_suppressed",
            // Round 61 Area C (F7):
            // isArchived / isExpired /
            // isRevoked / isSuspended /
            // isPaused invert too (snake
            // twins too).
            "isArchived", "is_archived",
            "isExpired", "is_expired",
            "isRevoked", "is_revoked",
            "isSuspended", "is_suspended",
            "isPaused", "is_paused",
            // Round 62 Area C (F7):
            // isRemoved / isBanned /
            // isOffline / isDraft invert
            // too (snake twins too).
            "isRemoved", "is_removed",
            "isBanned", "is_banned",
            "isOffline", "is_offline",
            "isDraft", "is_draft",
            // Round 63 Area C (F7): the
            // bare inverse keys removed /
            // draft / offline / archived
            // invert like their is- kin.
            "removed", "draft",
            "offline", "archived",
            // Round 64 Area C (F5): the
            // bare inverse keys expired /
            // revoked / suspended /
            // paused / locked / muted /
            // shelved / parked /
            // retired / deprecated /
            // stopped / trashed /
            // frozen / void invert like
            // their is- kin.
            "expired", "revoked",
            "suspended", "paused",
            "locked", "muted",
            "shelved", "parked",
            "retired", "deprecated",
            "stopped", "trashed",
            "frozen", "void"
        )) {
            if (!obj.has(key) || obj.isNull(key)) {
                continue
            }
            val raw = obj.opt(key)
            val recognisedFalse = when (raw) {
                is Boolean -> !raw
                is Number -> raw.toDouble() == 0.0
                // Only an explicit negation
                // clears an inverse key —
                // hidden:"hide" / disabled:
                // "disable" still inactivate.
                is String -> raw.trim()
                    .lowercase(Locale.ROOT) in
                    setOf(
                        "false", "0", "no", "off",
                        "n", "f"
                    )
                else -> false
            }
            if (!recognisedFalse) return false
        }
        for (key in listOf("status", "state")) {
            val raw = obj.opt(key) as? String
                ?: continue
            if (raw.length > 64) return false
            when (raw.trim().lowercase(Locale.ROOT)
                .replace('-', '_').replace(' ', '_')) {
                "active", "live", "published",
                "enabled",
                // Round 58 Area C (F7):
                // visible / approved are live.
                "visible", "approved",
                // Round 59 Area C (F7):
                // online / available / open /
                // public / ready / confirmed /
                // verified are live.
                "online", "available",
                "open", "public", "ready",
                "confirmed", "verified",
                "ok",
                // Round 60 Area C (F7):
                // current / operational /
                // running / valid / allowed /
                // shown / displayed / listed
                // are live.
                "current", "operational",
                "running", "valid",
                "allowed", "shown",
                "displayed", "listed",
                // Round 61 Area C (F7):
                // in_service / in_effect /
                // serving / healthy /
                // nominal are live.
                "in_service", "in_effect",
                "serving", "healthy",
                "nominal",
                // Round 62 Area C (F7):
                // in_operation / on_air /
                // functioning are live.
                "in_operation", "on_air",
                "functioning",
                // Round 64 Area C (F5):
                // released / issued /
                // posted / accepted are
                // live.
                "released", "issued",
                "posted", "accepted" -> Unit
                "paused", "deleted", "retracted",
                "removed", "draft", "archived",
                "inactive", "disabled",
                // Round 58 Area C (F7):
                // hidden / suspended /
                // expired / revoked / void /
                // frozen / on_hold import
                // inactive, never active.
                "hidden", "suspended",
                "expired", "revoked", "void",
                "frozen", "on_hold",
                // Round 60 Area C (F7):
                // blocked / banned / locked /
                // muted / shelved / parked /
                // suppressed / retired /
                // deprecated / obsolete /
                // stopped / halted /
                // terminated / trashed
                // import inactive.
                "blocked", "banned",
                "locked", "muted", "shelved",
                "parked", "suppressed",
                "retired", "deprecated",
                "obsolete", "stopped",
                "halted", "terminated",
                "trashed" ->
                    return false
                "" -> Unit
                else -> return false
            }
        }
        for (key in listOf(
            "active", "isActive", "is_active", "enabled",
            // Round 58 Area C (F7):
            // isEnabled / visible /
            // isPublished read like active.
            "isEnabled", "visible",
            "isPublished",
            // Round 59 Area C (F7):
            // isVisible / is-active /
            // is-enabled / is-published
            // and snake twins.
            "isVisible", "is_visible",
            "is-active", "is-enabled",
            "is-published",
            "is_enabled", "is_published",
            // Round 60 Area C (F7):
            // isShown / isDisplayed /
            // isListed / shown / displayed /
            // listed read like active.
            "isShown", "is_shown",
            "isDisplayed", "is_displayed",
            "isListed", "is_listed",
            "shown", "displayed", "listed",
            // Round 61 Area C (F7):
            // isAvailable / isLive /
            // is_open read like active
            // (twins too).
            "isAvailable", "is_available",
            "isLive", "is_live",
            "is_open", "isOpen",
            // Round 62 Area C (F7):
            // enabledFlag / liveFlag /
            // availableFlag /
            // currentlyActive read like
            // active (twins too).
            "enabledFlag", "enabled_flag",
            "liveFlag", "live_flag",
            "availableFlag",
            "available_flag",
            "currentlyActive",
            "currently_active",
            // Round 63 Area C (F7):
            // activeFlag / isActiveFlag
            // read like active (twins
            // too, and the kebab twins
            // of the Round 62 keys).
            "activeFlag", "active_flag",
            "active-flag",
            "isActiveFlag",
            "is_active_flag",
            "is-active-flag",
            "enabled-flag", "live-flag",
            "available-flag",
            "currently-active",
            // Round 64 Area C (F5): the
            // bare keys published /
            // approved / live / online /
            // available / open / public
            // / ready / confirmed /
            // verified read like active.
            "published", "approved",
            "live", "online",
            "available", "open",
            "public", "ready",
            "confirmed", "verified"
        )) {
            flagValue(key)?.let { return it }
        }
        return true
    }

    // Round 14 Area C (P2-2): keywords/keywordsNorm for books,
    // notes, Q&A and durood all import through here — trim +
    // lowercase + distinct (see normalizeKeywords), so the
    // stored JSON, the fetch text and the scorer all agree.
    private fun stringList(
        array: JSONArray?,
        maxCount: Int = MAX_KEYWORDS
    ): List<String> {
        if (array == null) return emptyList()
        // Round 37 Area C (F10): lazy — a mega array
        // stops being scanned once the keyword cap
        // fills (see normalizeKeywords).
        return normalizeKeywords(
            sequence {
                for (i in 0 until array.length()) {
                    if (!array.isNull(i)) yield(array.optString(i))
                }
            }.asIterable(),
            maxCount
        )
    }

    // Round 17 Area C (P3): the stored keywordsNorm, or the
    // derived form when the file carries none.
    // Round 18 Area C (P3-4): MERGED, not stored-or-derived —
    // stored phrases expand to singles and the keywords +
    // title/question/fazilat derivation always joins, so a
    // phrase-only or name-only row is findable by one word.
    private fun derivedNormFor(
        obj: JSONObject,
        fallbackTexts: List<String>,
        keywords: List<String> = stringList(
            obj.optJSONArray("keywords")
        )
    ): List<String> = mergeKeywordsNorm(
        stringList(
            obj.optJSONArray("keywordsNorm"), MAX_KEYWORDS_NORM
        ),
        keywords,
        fallbackTexts
    )

    private fun stringListJson(array: JSONArray?): String {
        val list = stringList(array)
        return org.json.JSONArray(list).toString()
    }

    // Manifest check every 30 minutes while the app is open (owner
    // spec 15:06 — the 40-minute promise: a delta with a newly added
    // book/answer must reach the user inside the window). Same shape
    // as UpdateCheckWorker: WorkManager retries on failure via
    // backoff, and the sync itself never throws, so a failed check
    // simply retries at the next 30-minute tick.
    class LocalDataSyncWorker(
        appContext: Context,
        params: WorkerParameters
    ) : CoroutineWorker(appContext, params) {
        override suspend fun doWork(): Result {
            // Round 3 Area C: self-chain — an incomplete sync
            // returns Result.retry() so WorkManager's backoff
            // re-runs THIS worker. Before, doWork always
            // succeeded and relied on syncNow enqueueing a fresh
            // retry; with KEEP that enqueue was dropped while
            // this run was still the pending unique work, and
            // the chain died until the 30-min periodic tick.
            val complete = runCatching {
                syncNow(applicationContext, fromRetryWorker = true)
            }.getOrElse { e ->
                // Round 4 Area C (P3): a cancelled worker is
                // cancelled, not a retryable incomplete sync.
                if (e is CancellationException) throw e
                false
            }
            return if (complete) Result.success() else Result.retry()
        }

        companion object {
            private const val UNIQUE_LOCAL_DATA_SYNC_WORK = "one_crore_local_data_sync_30min"
            private const val UNIQUE_LOCAL_DATA_SYNC_RETRY = "one_crore_local_data_sync_retry"

            // RESUME RULE (owner spec 15:21): a one-time job that
            // fires as soon as the net returns (CONNECTED constraint)
            // and retries with exponential backoff. The worker calls
            // syncNow; if the data is still incomplete, syncNow
            // queues this again — the chain only ends on success.
            // Round 3 Area C: REPLACE, not KEEP — a fresh failure
            // replaces the pending retry (new backoff/constraint
            // evaluation) instead of being dropped because an
            // older retry is still queued. The running worker
            // never calls this for itself (fromRetryWorker), so
            // REPLACE cannot cancel a live sync into a loop.
            fun scheduleRetry(context: Context) {
                val appContext = context.applicationContext
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
                val request = OneTimeWorkRequestBuilder<LocalDataSyncWorker>()
                    .setConstraints(constraints)
                    .setBackoffCriteria(
                        BackoffPolicy.EXPONENTIAL,
                        30, TimeUnit.SECONDS
                    )
                    .build()
                try {
                    WorkManager.getInstance(appContext).enqueueUniqueWork(
                        UNIQUE_LOCAL_DATA_SYNC_RETRY,
                        ExistingWorkPolicy.REPLACE,
                        request
                    )
                } catch (_: IllegalStateException) {
                    // Ignored in test environments where WorkManager is intentionally uninitialized
                }
            }

            fun schedulePeriodicCheck(context: Context) {
                val appContext = context.applicationContext
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
                val request = PeriodicWorkRequestBuilder<LocalDataSyncWorker>(30, TimeUnit.MINUTES)
                    .setConstraints(constraints)
                    .build()
                try {
                    // Fix 156: UPDATE, not KEEP — code 155 renamed
                    // this worker, so a KEEP-preserved schedule from
                    // an older build named a dead class forever
                    // (same break as SyncWorker).
                    WorkManager.getInstance(appContext).enqueueUniquePeriodicWork(
                        UNIQUE_LOCAL_DATA_SYNC_WORK,
                        ExistingPeriodicWorkPolicy.UPDATE,
                        request
                    )
                } catch (_: IllegalStateException) {
                    // Ignored in test environments where WorkManager is intentionally uninitialized
                }
            }
        }
    }
}
