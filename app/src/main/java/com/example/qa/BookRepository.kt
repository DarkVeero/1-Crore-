package com.example.qa

import android.content.Context
import com.example.R
import com.google.firebase.firestore.FirebaseFirestore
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
    val entries: List<BookEntry> = emptyList()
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
     * the named book, in volume order, together; (2) when the Drive
     * index has nothing at all, Dawat-e-Islami's live search API is
     * asked and its real books are shown (title + cover + direct
     * download link). Only results that really came back are shown.
     */
    suspend fun search(query: String): BookSearchOutcome {
        val tokens = tokenize(query)
        if (tokens.isEmpty()) return BookSearchOutcome()
        val setRequest = isSetRequest(query)
        val firstN = firstVolumesCount(query)
        // Single-field array-contains-any only: covered by the built-in
        // single-field index, so no composite index is ever needed. The
        // active flag is filtered in code below.
        val snapshot = firestore.collection("qa_books")
            .whereArrayContainsAny("keywords", tokens)
            .limit((if (setRequest) MAX_SET_RESULTS else MAX_RESULTS).toLong())
            .get()
            .await()
        val requested = requestedType(query)
        val requestedVol = requestedVolume(query)
        val scored = scoreDocs(snapshot.documents, tokens, requested)
        if (scored.isNotEmpty()) {
            val ordered = if (setRequest) {
                mergeLiveSet(orderSet(scored.map { (entry, _) -> entry }, firstN), tokens, firstN)
            } else {
                // Fix 277 (B-NEW-4): a single-volume request keeps only
                // that volume (when the index holds it), best match first.
                filterToVolume(rerankBooks(query, scored.map { (entry, _) -> entry }), requestedVol)
            }
            return BookSearchOutcome(entries = ordered)
        }
        if (!GeminiBookSuggest.isAvailable()) {
            // Fix 270: no Gemini either — the live search still answers.
            return BookSearchOutcome(entries = filterToVolume(liveBooks(query), requestedVol))
        }
        // Fix 253: the suggest-titles instruction comes from qa_config
        // when present (owner-editable, no app update needed).
        val config = runCatching { QaConfigStore.fetch(context) }.getOrDefault(QaConfig())
        val titles = GeminiBookSuggest.suggestTitles(query, config.aiBookInstruction)
        val aiEntries = mutableListOf<BookEntry>()
        for (title in titles) {
            val titleTokens = tokenize(title)
            if (titleTokens.isEmpty()) continue
            val titleSnapshot = firestore.collection("qa_books")
                .whereArrayContainsAny("keywords", titleTokens)
                .limit(MAX_RESULTS.toLong())
                .get()
                .await()
            for ((entry, _) in scoreDocs(titleSnapshot.documents, titleTokens, requestedType(title))) {
                if (aiEntries.none { it.id == entry.id }) aiEntries.add(entry)
            }
            if (aiEntries.size >= MAX_RESULTS) break
        }
        if (aiEntries.isNotEmpty()) {
            val ordered = if (setRequest) {
                mergeLiveSet(orderSet(aiEntries, firstN), tokens, firstN)
            } else filterToVolume(aiEntries.take(MAX_RESULTS), requestedVol)
            return BookSearchOutcome(entries = ordered)
        }
        // Fix 270: Drive + Gemini both empty — ask Dawat-e-Islami live.
        // Fix 277 (B-NEW-4): the live set is filtered to the requested
        // volume too, when it holds it.
        return BookSearchOutcome(entries = filterToVolume(liveBooks(query), requestedVol))
    }

    // Fix 270: a set is only complete when it holds EVERY volume. The
    // Drive index may hold just 2 volumes of a 20-volume book (Bahar-e-
    // Shari'at: only English jild 1–2 today) — so a set request also asks
    // the live search and fills the gaps with its real volumes, Drive
    // entries first, then live ones, all re-ordered by volume number.
    // Any live failure simply leaves the Drive set as it is.
    // Fix 277 (B-NEW-9): dedup on a NORMALISED key, not the exact
    // title — "Bahar-e-Shari'at" vs "Bahar e Shariat" differ in
    // punctuation only and used to appear as two volumes. The key is
    // the base title (volume words/number stripped) with all
    // punctuation and spaces removed, plus the parsed volume number,
    // so the same volume in two spellings dedups while different
    // volumes of one book stay distinct.
    internal fun bookDedupKey(entry: BookEntry): String {
        val base = entry.title.lowercase()
            .replace(Regex("(?i)(jild|جلد|vol\\.?|volume)\\s*-?\\s*\\d+"), "")
        val normalised = base.filter { it.isLetterOrDigit() }
        return "$normalised|${volumeNumber(entry) ?: ""}"
    }

    private suspend fun mergeLiveSet(
        driveSet: List<BookEntry>,
        tokens: List<String>,
        firstN: Int?
    ): List<BookEntry> {
        val live = runCatching {
            DiLiveSearch.searchBooks(tokens.joinToString(" "))
        }.getOrDefault(emptyList())
        if (live.isEmpty()) return driveSet
        val seen = driveSet.map { bookDedupKey(it) }.toSet()
        val missing = live.filter { bookDedupKey(it) !in seen }
        if (missing.isEmpty()) return driveSet
        return orderSet(driveSet + missing, firstN)
    }

    // Fix 270: live books from Dawat-e-Islami's own search API, best
    // first as returned. Only real hits are ever shown; any failure
    // returns empty and the caller shows "Not available yet".
    private suspend fun liveBooks(query: String): List<BookEntry> {
        return runCatching { DiLiveSearch.searchBooks(query) }.getOrDefault(emptyList())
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
    // never matched and every live volume sorted as unnumbered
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
    private suspend fun rerankBooks(query: String, entries: List<BookEntry>): List<BookEntry> {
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
