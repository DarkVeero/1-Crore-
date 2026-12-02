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
            "de", "do", "link", "لنک", "کتاب", "ڈاؤن", "لوڈ"
        )

        private const val MAX_QUERY_TOKENS = 10
        private const val MAX_RESULTS = 10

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
     */
    suspend fun search(query: String): BookSearchOutcome {
        val tokens = tokenize(query)
        if (tokens.isEmpty()) return BookSearchOutcome()
        // Single-field array-contains-any only: covered by the built-in
        // single-field index, so no composite index is ever needed. The
        // active flag is filtered in code below.
        val snapshot = firestore.collection("qa_books")
            .whereArrayContainsAny("keywords", tokens)
            .limit(MAX_RESULTS.toLong())
            .get()
            .await()
        val requested = requestedType(query)
        val scored = scoreDocs(snapshot.documents, tokens, requested)
        if (scored.isNotEmpty()) {
            return BookSearchOutcome(entries = rerankBooks(query, scored.map { (entry, _) -> entry }))
        }
        if (!GeminiBookSuggest.isAvailable()) return BookSearchOutcome()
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
        return BookSearchOutcome(entries = aiEntries.take(MAX_RESULTS))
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
            val entry = BookEntry(
                id = doc.id,
                title = data["title"] as? String ?: "",
                type = data["type"] as? String ?: "book",
                source = source,
                driveUrl = data["driveUrl"] as? String ?: "",
                // Fix 252: Dawat-e-Islami books carry their own direct
                // download link; Drive books keep the uc-built link.
                downloadUrl = if (source == "dawateislami") {
                    data["downloadUrl"] as? String ?: ""
                } else {
                    "https://drive.google.com/uc?export=download&id=$fileId"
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
