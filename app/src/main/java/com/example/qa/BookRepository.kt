package com.example.qa

import android.content.Context
import com.example.R
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.tasks.await

// Fix 249 (Book PDF Finder, 2 Dec 2026): cloud book search.
// The index lives in Firestore (qa_books) — tiny text records only
// (title + Drive link + type + keywords + size). The PDFs themselves stay
// on Drive, never in Firestore and never in the app, so the index costs
// almost nothing and new books need no app update. Same free keyword
// matching as QaRepository: single-field array-contains-any, no composite
// index, Spark plan, no Cloud Function, no card, no payment.
//
// Routing (owner decisions, 2 Dec 2026):
// - A book word (pdf / kitab / book / sharh / notes / download / paper /
//   guide, any language) means the user wants the BOOK — show its Drive
//   links. Book words win over question words.
// - A full question (question words, or a "?" — the mark itself is
//   optional) means the user wants an ANSWER — the caller runs the Ask
//   search instead, and the answer comes with its Fatawa reference.
// - Neither (a plain name like "Bahar-e-Shari'at") is treated as a book
//   request by the caller's fallback: answers first, books when no
//   answer matches.
// - Order follows the question: Sharh asked -> Sharh first, then the
//   book below; Notes asked -> Notes plus all the book's items; plain
//   name -> Book, Sharh, Notes, Past Paper, Guide.

data class BookEntry(
    val id: String = "",
    val title: String = "",
    val type: String = "book",
    // Fix 252: 'drive' (Jamia Drive, default) or 'dawateislami' (their
    // server: direct download link + cover image, no Drive involved).
    val source: String = "drive",
    val driveUrl: String = "",
    // Direct download link — Drive handles the download itself.
    val downloadUrl: String = "",
    // Fix 252: cover image URL (Dawat-e-Islami books only, their server).
    val coverUrl: String = "",
    val bookName: String = "",
    val volume: String? = null,
    // English label ("First year" ... "Eighth year",
    // "Specialization in Fiqh"); yearUr keeps the Urdu year.
    val year: String? = null,
    val yearUr: String? = null,
    val audience: String? = null,
    val language: String = "ur",
    val sizeBytes: Long = 0,
    val sizeMB: Double = 0.0,
    val keywords: List<String> = emptyList(),
    val active: Boolean = true
)

data class BookSearchOutcome(
    val entries: List<BookEntry> = emptyList(),
    // Fix 282 (Round 13, R12-B-P2-3 twin): true when the stored
    // Firestore read failed, so the caller does NOT log the request
    // as unanswered — the book may be in the index, the read just
    // failed. False on the normal empty path.
    val searchFailed: Boolean = false,
    // Fix 288 (search speed, owner order 3 Dec 2026): false for set
    // requests (volume order is the order — never reranked), for the
    // Gemini-miss path (no rerank on AI-suggested titles, as before),
    // and when the keyword results are decisive (top score >= 2x the
    // second, or top matched >= 4). The dialog background-reranks only
    // while this is true.
    val rerankable: Boolean = true
)

// Words that mean "I want the book / PDF itself".
private val BOOK_WORDS = setOf(
    "pdf", "book", "books", "kitab", "kitaab", "sharh", "sharah",
    "notes", "note", "download", "guide", "paper", "papers", "link",
    "شرح", "شروحات", "شروح", "نوٹس", "نوتس", "نوٹ", "پیپر", "پیپرز",
    "گائیڈ", "کتاب", "لنک", "ڈاؤن", "لوڈ"
)

// Words that mean "this is a question, give me the answer".
private val QUESTION_WORDS = setOf(
    "kya", "kia", "kaise", "kaisa", "kyun", "kyon", "kab", "kahan",
    "kaun", "kis", "kisne", "kisko", "kitna", "kitni", "kya hai",
    "what", "how", "why", "when", "where", "who", "which", "should",
    "کیا", "کیسے", "کیوں", "کب", "کہاں", "کون", "کس", "کتنا", "کیسا"
)

fun isBookRequest(query: String): Boolean {
    val lower = query.lowercase()
    return BOOK_WORDS.any { lower.contains(it) }
}

fun isQuestionText(query: String): Boolean {
    val lower = query.lowercase()
    return lower.contains("?") || lower.contains("؟") ||
        QUESTION_WORDS.any { lower.contains(it) }
}

class BookRepository(private val context: Context) {

    private val firestore: FirebaseFirestore = FirebaseFirestore.getInstance(
        context.applicationContext.getString(R.string.firestore_database_id)
    )

    // Fix 288: in-memory search cache — query -> outcome. Access-ordered
    // LRU: the eldest entry is evicted past 20 queries; entries older
    // than 10 minutes are treated as a miss. Failed reads are never
    // cached. The cached outcome is never mutated — rerank and the
    // volume filter build new lists — so a repeat returns the same list
    // object safely.
    private data class CachedSearch(val outcome: BookSearchOutcome, val atMillis: Long)

    private val searchCache = object : LinkedHashMap<String, CachedSearch>(
        SEARCH_CACHE_MAX_ENTRIES, 0.75f, true
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, CachedSearch>
        ): Boolean = size > SEARCH_CACHE_MAX_ENTRIES
    }

    private fun cacheKey(query: String): String =
        query.trim().lowercase().replace(Regex("\\s+"), " ")

    companion object {
        // Same stopwords as QaRepository, plus words that carry no meaning
        // for a book search — "pdf" / "book" / "kitab" describe the WANT,
        // not the book, so they are dropped before the query.
        private val STOPWORDS = setOf(
            "kya", "kia", "hai", "hain", "ha", "hy", "ka", "ki", "ke", "ko", "se",
            "mein", "main", "mn", "aur", "ya", "yeh", "ye", "woh", "wo", "kis",
            "kaisa", "kaise", "kahan", "kab", "toh", "bhi", "hi", "na", "nahi",
            "ap", "aap", "mujhe", "mera", "meri", "mere", "iska", "iski", "us",
            "uski", "uska", "kuch", "konsa", "konsi", "kitna", "kitni",
            "what", "is", "the", "a", "an", "of", "how", "why", "when", "where",
            "are", "do", "does", "can", "should", "please", "tell", "me", "about",
            "کیا", "ہے", "ہیں", "کا", "کی", "کے", "کو", "سے", "میں", "اور", "یا",
            "یہ", "وہ", "تو", "بھی", "نہیں", "مجھے", "میرا", "میری", "کچھ",
            "کون", "کونسا", "کیسا", "کتنا",
            "pdf", "book", "books", "kitab", "kitaab", "download", "chahiye",
            "de", "do", "link", "لنک", "کتاب", "ڈاؤن", "لوڈ",
            // Fix 270: set words describe the WANT (all volumes / first
            // N volumes), not the book — dropped before the query; the
            // set itself is detected separately (isSetRequest below).
            "tamam", "saari", "sari", "kul", "poori", "puri", "jild",
            "jilden", "jildain", "pehli", "first", "volumes", "volume",
            "تمام", "ساری", "پہلی", "جلد", "جلدیں"
        )

        private const val MAX_QUERY_TOKENS = 10
        private const val MAX_RESULTS = 10
        // Fix 288: in-memory search cache — last 20 queries, 10-min TTL.
        private const val SEARCH_CACHE_MAX_ENTRIES = 20
        private const val SEARCH_CACHE_TTL_MILLIS = 10 * 60 * 1000L
        // Fix 270: a set request ("tamam jilden") needs every volume of
        // the book, not just the top 10 — the Firestore limit is raised
        // for set requests only.
        private const val MAX_SET_RESULTS = 30

        // Display order for a plain name: Book, Sharh, Notes, Past Paper,
        // Guide. When the query asks for one type, that type goes first.
        private fun typeRank(type: String, requested: String?): Int {
            if (requested != null && type == requested) return 0
            return when (type) {
                "book" -> 1
                "sharh" -> 2
                "notes" -> 3
                "past_paper" -> 4
                "guide" -> 5
                else -> 6
            }
        }
    }

    internal fun tokenize(query: String): List<String> {
        return query.lowercase()
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 2 && it !in STOPWORDS }
            .distinct()
            .take(MAX_QUERY_TOKENS)
    }

    private fun requestedType(query: String): String? {
        val lower = query.lowercase()
        return when {
            lower.contains("شرح") || lower.contains("sharh") || lower.contains("sharah") -> "sharh"
            lower.contains("نوٹس") || lower.contains("نوتس") || lower.contains("notes") || lower.contains("note") -> "notes"
            lower.contains("پیپر") || lower.contains("paper") -> "past_paper"
            lower.contains("گائیڈ") || lower.contains("guide") -> "guide"
            else -> null
        }
    }

    /**
     * Finds stored books closest to [query], best match first.
     * Score = matched keywords; a keyword also counts when it starts with
     * the query token (or the token starts with it), so half-typed words
     * rank better. The UI shows them 3 per page with a Next button.
     *
     * Fix 250: when the keyword search finds NOTHING, Gemini names the
     * most likely Dars-e-Nizami book title(s) for the query and those
     * titles are looked up in qa_books. Keyword search always runs
     * first; Gemini only runs on a miss. Gemini never writes answers —
     * it only names books, and only real Drive links are shown.
     *
     * Fix 270: two more layers, in order — (1) a SET request ("Bahar-e-
     * Shariat ki tamam jilden", "pehli 3 jild") returns every volume of
     * the named book, in volume order, together. (Round 13: the old
     * layer (2) — Dawat-e-Islami's live search API when the Drive index
     * had nothing — is removed by owner order 3 Dec 15:17 PKT (DI live
     * search OFF); the app serves only the seeded index now, and an
     * empty index means "Not available yet".)
     *
     * Fix 288 (search speed, owner order 3 Dec 2026): same split as
     * QaRepository — searchKeyword() returns the keyword-ordered
     * results at once (the dialog shows them immediately) and
     * rerankBooks() runs after in the background, re-sorting only
     * while the query hasn't changed. Set requests and the Gemini-miss
     * path never rerank, exactly as before. A history tap or repeated
     * query hits the in-memory cache instead of re-reading Firestore.
     */
    suspend fun searchKeyword(query: String): BookSearchOutcome {
        val key = cacheKey(query)
        searchCache[key]?.let { cached ->
            if (System.currentTimeMillis() - cached.atMillis < SEARCH_CACHE_TTL_MILLIS) {
                return cached.outcome
            }
        }
        val outcome = searchKeywordUncached(query)
        if (!outcome.searchFailed) {
            searchCache[key] = CachedSearch(outcome, System.currentTimeMillis())
        }
        return outcome
    }

    private suspend fun searchKeywordUncached(query: String): BookSearchOutcome {
        val tokens = tokenize(query)
        if (tokens.isEmpty()) return BookSearchOutcome()
        val setRequest = isSetRequest(query)
        val firstN = firstVolumesCount(query)
        // Single-field array-contains-any only: covered by the built-in
        // single-field index, so no composite index is ever needed. The
        // active flag is filtered in code below.
        // Fix 282 (Round 13, R12-B-P2-2): the Firestore read is wrapped
        // — a Firestore failure (permission, timeout, outage) used to
        // throw out of search() and the caller showed a generic error.
        // Now a null snapshot (throw) is treated as empty, so execution
        // falls through to Gemini below — the same pattern QaRepository
        // got in Fix 277 (B-NEW-23). There is no live fallback any more
        // (owner order 3 Dec 15:17 PKT — DI live search OFF; the app
        // serves only the seeded index).
        val snapshot = runCatching {
            firestore.collection("qa_books")
                .whereArrayContainsAny("keywords", tokens)
                .limit((if (setRequest) MAX_SET_RESULTS else MAX_RESULTS).toLong())
                .get()
                .await()
        }.getOrNull()
        // R12-B-P2-3 twin: a null snapshot means the stored read THREW
        // (get() never returns null) — remember it, so the outcome can
        // tell "read failed" from "read empty" and the caller skips the
        // unanswered log on infra failure.
        val storedFailed = snapshot == null
        val requested = requestedType(query)
        val requestedVol = requestedVolume(query)
        val scored = scoreDocs(snapshot?.documents.orEmpty(), tokens, requested)
        if (scored.isNotEmpty()) {
            // Fix 288: keyword order shows at once; the rerank runs in
            // the background (rerankBooks) — never here. Set requests
            // keep volume order and never rerank; a decisive keyword
            // result skips the rerank entirely (top score >= 2x the
            // second, or a top match of 4+ keywords).
            val ordered = if (setRequest) {
                // Round 13 (DI live search OFF): no mergeLiveSet any
                // more — the set is Drive-only. The B-NEW-9 dedup stays:
                // the seeded index can hold one volume twice under two
                // title spellings, so collapse same-volume duplicates
                // by the normalised key (Fix 282, R12-B-P3-3).
                orderSet(scored.map { (entry, _) -> entry }, firstN).distinctBy { bookDedupKey(it) }
            } else {
                // Fix 277 (B-NEW-4): a single-volume request keeps only
                // that volume (when the index holds it), best match first.
                filterToVolume(scored.map { (entry, _) -> entry }, requestedVol)
            }
            val top = scored.first().second
            val second = scored.getOrNull(1)?.second ?: 0
            val decisive = top >= 4 || (scored.size >= 2 && top >= 2 * second)
            return BookSearchOutcome(
                entries = ordered,
                rerankable = !setRequest && !decisive && ordered.size >= 2
            )
        }
        if (!GeminiBookSuggest.isAvailable()) {
            // Round 13 (owner order 3 Dec 15:17 PKT — DI live search
            // OFF): no Gemini either — nothing more to try; the caller
            // shows "Not available yet".
            return BookSearchOutcome(entries = emptyList(), searchFailed = storedFailed)
        }
        // Fix 253: the suggest-titles instruction comes from qa_config
        // when present (owner-editable, no app update needed).
        val config = runCatching { QaConfigStore.fetch(context) }.getOrDefault(QaConfig())
        val titles = GeminiBookSuggest.suggestTitles(query, config.aiBookInstruction)
        // Fix 288: the title lookups run CONCURRENTLY (async/awaitAll)
        // instead of one after another — up to 3 Firestore reads in
        // parallel. awaitAll keeps title order, so the merge below
        // still prefers the first-named title, exactly as before.
        val perTitle: List<List<BookEntry>> = coroutineScope {
            titles.map { title ->
                async {
                    val titleTokens = tokenize(title)
                    if (titleTokens.isEmpty()) return@async emptyList<BookEntry>()
                    // Fix 282 (R12-B-P2-2): same wrap as the first query — a
                    // throw here used to skip the rest of the search too. A
                    // failed title lookup is skipped (other titles still try);
                    // only when every title fails does execution reach the
                    // final empty result below.
                    val titleSnapshot = runCatching {
                        firestore.collection("qa_books")
                            .whereArrayContainsAny("keywords", titleTokens)
                            .limit(MAX_RESULTS.toLong())
                            .get()
                            .await()
                    }.getOrNull() ?: return@async emptyList<BookEntry>()
                    scoreDocs(titleSnapshot.documents, titleTokens, requestedType(title))
                        .map { (entry, _) -> entry }
                }
            }.awaitAll()
        }
        val aiEntries = mutableListOf<BookEntry>()
        for (list in perTitle) {
            for (entry in list) {
                if (aiEntries.none { it.id == entry.id }) aiEntries.add(entry)
            }
            if (aiEntries.size >= MAX_RESULTS) break
        }
        if (aiEntries.isNotEmpty()) {
            val ordered = if (setRequest) {
                orderSet(aiEntries, firstN).distinctBy { bookDedupKey(it) }
            } else filterToVolume(aiEntries.take(MAX_RESULTS), requestedVol)
            // Fix 288: no rerank on AI-suggested titles, as before.
            return BookSearchOutcome(entries = ordered, rerankable = false)
        }
        // Round 13 (owner order 3 Dec 15:17 PKT — DI live search OFF):
        // Drive + Gemini both empty — nothing more to try; the caller
        // shows "Not available yet".
        return BookSearchOutcome(entries = emptyList(), searchFailed = storedFailed)
    }

    // Fix 277 (B-NEW-9): dedup on a NORMALISED key, not the exact
    // title — "Bahar-e-Shari'at" vs "Bahar e Shariat" differ in
    // punctuation only and used to appear as two volumes. The key is
    // the base title (volume words/number stripped) with all
    // punctuation and spaces removed, plus the parsed volume number,
    // so the same volume in two spellings dedups while different
    // volumes of one book stay distinct. (Round 13: the seeded index
    // itself can hold one volume twice under two spellings, so the
    // set paths dedup the Drive-only set by this key; the live fill
    // it used to serve is removed — owner order 3 Dec 15:17 PKT,
    // DI live search OFF.)
    internal fun bookDedupKey(entry: BookEntry): String {
        val parsedVolume = volumeNumber(entry)
        // Fix 282 (R12-B-P3-3): Urdu/Arabic digits are normalised
        // FIRST, so "جلد ۳" strips like "jild 3" (the old \d was
        // ASCII-only and the jild regex never matched it).
        val digitsNormalised = entry.title.lowercase().map { ch ->
            when (ch) {
                in '۰'..'۹' -> ('0' + (ch - '۰'))
                in '٠'..'٩' -> ('0' + (ch - '٠'))
                else -> ch
            }
        }.joinToString("")
        var base = digitsNormalised
            .replace(Regex("(?i)(jild|جلد|vol\\.?|volume)\\s*-?\\s*\\d+"), "")
        // A trailing bare number ("Bahar-e-Shariat 1", "بہار شریعت ۲"
        // — digits already normalised above) is a volume suffix, not
        // part of the title — strip it, but ONLY when a volume was
        // actually parsed for this entry (the key already carries that
        // parsed volume). A title legitimately ending in a number with
        // no parsed volume (e.g. a year, "…2024") keeps it, so
        // different books never merge — and a 4-digit year is never
        // stripped even when a volume was parsed.
        if (parsedVolume != null) {
            val trailing = Regex("[\\s\\-–—]*(\\d+)\\s*$").find(base)
            if (trailing != null) {
                val num = trailing.groupValues.getOrNull(1).orEmpty()
                val isYear = num.length == 4 && (num.toIntOrNull() ?: 0) in 1900..2099
                if (!isYear) base = base.substring(0, trailing.range.first)
            }
        }
        val normalised = base.filter { it.isLetterOrDigit() }
        return "$normalised|${parsedVolume ?: ""}"
    }

    // Fix 277 (B-NEW-4): "Bahar-e-Shariat jild 2" — extract the single
    // volume number the user asked for. tokenize() drops "jild"
    // (stopword) and "2" (1 char), so without this the volume was lost
    // entirely and every volume came back unordered. Latin + Urdu digits.
    internal fun requestedVolume(query: String): Int? {
        val normalized = query.map { ch ->
            when (ch) {
                in '۰'..'۹' -> ('0' + (ch - '۰'))
                in '٠'..'٩' -> ('0' + (ch - '٠'))
                else -> ch
            }
        }.joinToString("")
        val match = Regex("(?i)(jild|جلد|vol\\.?|volume)\\s*-?\\s*(\\d+)").find(normalized)
            ?: Regex("(?i)(\\d+)\\s*(jild|جلد|volume)").find(normalized)
        return match?.groupValues?.getOrNull(2)?.toIntOrNull()
            ?: match?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    // Fix 277 (B-NEW-4): keep only the requested volume when at least
    // one entry carries it; otherwise return the list untouched (a
    // volume the index does not hold must not blank the results).
    internal fun filterToVolume(entries: List<BookEntry>, volume: Int?): List<BookEntry> {
        if (volume == null) return entries
        val kept = entries.filter { volumeNumber(it) == volume }
        return if (kept.isNotEmpty()) kept else entries
    }

    // Fix 270: "tamam jilden" / "saari jilden" / "kul jilden" / "all
    // volumes" / "pehli N jild" / "first N volumes" — the user wants the
    // whole set (or its first N), not one book.
    internal fun isSetRequest(query: String): Boolean {
        val lower = query.lowercase()
        val hasVolumeWord = lower.contains("jild") || lower.contains("جلد") ||
            lower.contains("volume")
        if (!hasVolumeWord) return false
        return lower.contains("tamam") || lower.contains("تمام") ||
            lower.contains("saari") || lower.contains("sari") ||
            lower.contains("ساری") || lower.contains("kul") ||
            lower.contains("all") || lower.contains("poori") ||
            lower.contains("puri") || lower.contains("پوری") ||
            lower.contains("pehli") || lower.contains("پہلی") ||
            lower.contains("first")
    }

    // Fix 270: "pehli 3 jild" / "first 3 volumes" -> 3; no number -> all.
    internal fun firstVolumesCount(query: String): Int? {
        val normalized = query.map { ch ->
            when (ch) {
                in '۰'..'۹' -> ('0' + (ch - '۰'))
                in '٠'..'٩' -> ('0' + (ch - '٠'))
                else -> ch
            }
        }.joinToString("")
        val match = Regex("(?i)(pehli|first|پہلی)\\s*(\\d+)").find(normalized)
            ?: Regex("(?i)(\\d+)\\s*(jild|جلد|volume)").find(normalized)
        return match?.groupValues?.getOrNull(2)?.toIntOrNull()
            ?: match?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    // Fix 270: a set is the named book's volumes only (not its sharh /
    // guides), in volume order (1, 2, 3 …), unnumbered entries last.
    // When the user asked for the first N, only those N are returned.
    internal fun orderSet(entries: List<BookEntry>, firstN: Int?): List<BookEntry> {
        val volumes = entries.filter { it.type == "book" }
        val base = if (volumes.isNotEmpty()) volumes else entries
        val sorted = base.sortedWith(
            compareBy<BookEntry> { volumeNumber(it) ?: Int.MAX_VALUE }
                .thenBy { it.title }
        )
        return if (firstN != null && firstN > 0) sorted.take(firstN) else sorted
    }

    // Fix 270: volume number from the volume field ("جلد 1") or the
    // title ("Bahar-e-Shariat jild-1"). Latin + Urdu digits. Null when
    // the entry carries no volume number.
    // Fix 277 (B-NEW-3): a bare-digits volume field ("1") is accepted
    // before the jild/vol regex — the regex needs a prefix, so "1"
    // never matched and every unnumbered volume sorted as unnumbered
    // (Int.MAX_VALUE), putting jild-10 before jild-2.
    internal fun volumeNumber(entry: BookEntry): Int? {
        entry.volume?.trim()?.toIntOrNull()?.let { return it }
        val text = entry.volume ?: entry.title
        val normalized = text.map { ch ->
            when (ch) {
                in '۰'..'۹' -> ('0' + (ch - '۰'))
                in '٠'..'٩' -> ('0' + (ch - '٠'))
                else -> ch
            }
        }.joinToString("")
        val match = Regex("(?i)(jild|جلد|vol\\.?|volume)\\s*-?\\s*(\\d+)").find(normalized)
        return match?.groupValues?.getOrNull(2)?.toIntOrNull()
    }

    // Fix 253: AI rerank — when the AI is on and available, Gemini
    // orders the found books best-first for the question (it only orders
    // stored entries, never writes text). Any failure keeps the keyword
    // order; items the AI leaves out stay at the end.
    // Fix 288: now PUBLIC and called by the dialog AFTER the keyword
    // results are already on screen — the dialog guards staleness (a
    // rerank that lands after a newer search is dropped), so this
    // function itself stays a pure reorder of the given entries.
    suspend fun rerankBooks(query: String, entries: List<BookEntry>): List<BookEntry> {
        if (entries.size < 2 || !GeminiBookSuggest.isAvailable()) return entries
        val config = runCatching { QaConfigStore.fetch(context) }.getOrDefault(QaConfig())
        if (!config.aiEnabled) return entries
        val orderedIds = GeminiBookSuggest.rerankIds(
            query,
            entries.map { it.id to it.title },
            config.aiBookInstruction
        )
        if (orderedIds.isEmpty()) return entries
        val byId = entries.associateBy { it.id }
        val ranked = orderedIds.mapNotNull { byId[it] }
        if (ranked.isEmpty()) return entries
        val leftOut = entries.filter { it.id !in orderedIds.toSet() }
        return ranked + leftOut
    }

    private fun scoreDocs(
        documents: List<com.google.firebase.firestore.DocumentSnapshot>,
        tokens: List<String>,
        requested: String?
    ): List<Pair<BookEntry, Int>> {
        return documents.mapNotNull { doc ->
            val data = doc.data ?: return@mapNotNull null
            val fileId = doc.id.removePrefix("qb_")
            val source = data["source"] as? String ?: "drive"
            val storedDriveUrl = data["driveUrl"] as? String ?: ""
            val entry = BookEntry(
                id = doc.id,
                title = data["title"] as? String ?: "",
                type = data["type"] as? String ?: "book",
                source = source,
                driveUrl = storedDriveUrl,
                // Fix 252: Dawat-e-Islami books carry their own direct
                // download link; Drive books keep the uc-built link.
                // Fix 277 (B-NEW-10): the Drive download link is built
                // from the STORED driveUrl (file id parsed out of it),
                // not from the doc id — the old code assumed every doc
                // id was "qb_<DriveFileId>", so any other doc id yielded
                // a wrong/missing file. Falls back to the doc id only
                // when the stored URL carries no parseable file id.
                downloadUrl = if (source == "dawateislami") {
                    data["downloadUrl"] as? String ?: ""
                } else {
                    val driveFileId = Regex("/file/d/([^/]+)")
                        .find(storedDriveUrl)?.groupValues?.getOrNull(1)
                        // Fix 282 (R12-B-P3-4): also accept /open?id=
                        // and /uc?id= stored-URL forms before falling
                        // back to the doc id.
                        ?: Regex("[?&]id=([^&]+)")
                            .find(storedDriveUrl)?.groupValues?.getOrNull(1)
                        ?: fileId
                    "https://drive.google.com/uc?export=download&id=$driveFileId"
                },
                coverUrl = data["coverUrl"] as? String ?: "",
                bookName = data["bookName"] as? String ?: "",
                volume = data["volume"] as? String?,
                year = data["year"] as? String?,
                yearUr = data["yearUr"] as? String?,
                audience = data["audience"] as? String?,
                language = data["language"] as? String ?: "ur",
                sizeBytes = (data["sizeBytes"] as? Number)?.toLong() ?: 0L,
                sizeMB = (data["sizeMB"] as? Number)?.toDouble() ?: 0.0,
                keywords = (data["keywords"] as? List<*>)?.mapNotNull { it as? String } ?: emptyList(),
                active = data["active"] as? Boolean ?: false
            )
            // Fix 252: a valid link depends on the source — a Dawat-e-Islami
            // book needs its downloadUrl, a Drive book needs its driveUrl.
            val hasLink = if (source == "dawateislami") entry.downloadUrl.isNotEmpty() else entry.driveUrl.isNotEmpty()
            if (!entry.active || entry.title.isEmpty() || !hasLink) {
                return@mapNotNull null
            }
            val matched = entry.keywords.count { kw ->
                tokens.any { tok -> kw == tok || kw.startsWith(tok) || tok.startsWith(kw) }
            }
            if (matched <= 0) return@mapNotNull null
            entry to matched
        }.sortedWith(
            // Fix 252: best match first — a requested type (sharh/notes
            // asked) still wins, then matched keywords decide, then the
            // plain type order breaks ties. (Before: type rank decided
            // first, so a 1-keyword match could outrank the right book.)
            compareBy<Pair<BookEntry, Int>> { (entry, _) ->
                if (requested != null && entry.type == requested) 0 else 1
            }
                .thenByDescending { (_, matched) -> matched }
                .thenBy { (entry, _) -> typeRank(entry.type, requested) }
        )
    }
}
