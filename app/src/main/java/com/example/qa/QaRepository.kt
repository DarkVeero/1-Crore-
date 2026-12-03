package com.example.qa

import android.content.Context
import com.example.R
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.tasks.await

// Fix 247 (Ask Any Question, 2 Dec 2026): cloud Q&A search.
// Knowledge lives in Firestore (qa_knowledge) — never in the app — so new
// answers reach every user with no app update and the APK size never grows.
// Phase 1 matching is keyword based and runs on direct Firestore queries:
// free on the Spark plan, no Cloud Function, no card, no payment.
// The search NEVER invents an answer — it only returns stored entries.
// No match at all means the caller shows "Not available yet".

data class QaEntry(
    val id: String = "",
    val question: String = "",
    // Fix 251 (2 Dec 2026): the answer in 3 languages — Urdu (exact book
    // text, primary), English, Arabic. Roman Urdu removed by owner order.
    // Arabic quotes inside any language version stay Arabic, never translated.
    val answer: String = "",
    val answerEn: String = "",
    val answerAr: String = "",
    // Fix 251: per-language question + reference, and a card title.
    // Fix 262: the title follows the picked language too (titleEn /
    // titleAr) — English title in English, Arabic title in Arabic.
    // Fix 267: the question in Urdu script (questionUr) — so the share's
    // Q line follows the picked language in Urdu mode too, instead of
    // falling back to the Roman-Urdu `question`.
    val questionEn: String = "",
    val questionAr: String = "",
    val questionUr: String = "",
    val referenceEn: String = "",
    val referenceAr: String = "",
    val title: String = "",
    val titleEn: String = "",
    val titleAr: String = "",
    val bookName: String = "",
    val reference: String = "",
    val category: String = "",
    val keywords: List<String> = emptyList(),
    val active: Boolean = true
)

data class QaSearchOutcome(
    val entries: List<QaEntry> = emptyList()
)

class QaRepository(private val context: Context) {

    private val firestore: FirebaseFirestore = FirebaseFirestore.getInstance(
        context.applicationContext.getString(R.string.firestore_database_id)
    )

    companion object {
        // Words that carry no meaning for matching — dropped before the query.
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
            "کون", "کونسا", "کیسا", "کتنا"
        )

        // array-contains-any accepts at most 10 values.
        private const val MAX_QUERY_TOKENS = 10
        private const val MAX_RESULTS = 10
    }

    internal fun tokenize(question: String): List<String> {
        return question.lowercase()
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 2 && it !in STOPWORDS }
            .distinct()
            .take(MAX_QUERY_TOKENS)
    }

    /**
     * Finds stored answers closest to [question], best match first.
     * Score = number of matched keywords. The UI shows them 3 per page with a
     * Next button. A Fatwa entry reaches the top ranks when its keywords
     * overlap the question — that is how a Fatwa attaches next to a direct
     * answer that does not fully cover the question.
     */
    suspend fun search(question: String): QaSearchOutcome {
        val tokens = tokenize(question)
        if (tokens.isEmpty()) return QaSearchOutcome()
        // Single-field array-contains-any only: covered by the built-in
        // single-field index, so no composite index is ever needed. The
        // active flag is filtered in code below.
        val snapshot = firestore.collection("qa_knowledge")
            .whereArrayContainsAny("keywords", tokens)
            .limit(MAX_RESULTS.toLong())
            .get()
            .await()
        val scored = snapshot.documents.mapNotNull { doc ->
            val data = doc.data ?: return@mapNotNull null
            val entry = QaEntry(
                id = doc.id,
                question = data["question"] as? String ?: "",
                answer = data["answer"] as? String ?: "",
                answerEn = data["answerEn"] as? String ?: "",
                answerAr = data["answerAr"] as? String ?: "",
                questionEn = data["questionEn"] as? String ?: "",
                questionAr = data["questionAr"] as? String ?: "",
                // Fix 267: Urdu-script question for the Urdu-mode share.
                questionUr = data["questionUr"] as? String ?: "",
                referenceEn = data["referenceEn"] as? String ?: "",
                referenceAr = data["referenceAr"] as? String ?: "",
                title = data["title"] as? String ?: "",
                titleEn = data["titleEn"] as? String ?: "",
                titleAr = data["titleAr"] as? String ?: "",
                bookName = data["bookName"] as? String ?: "",
                reference = data["reference"] as? String ?: "",
                category = data["category"] as? String ?: "",
                keywords = (data["keywords"] as? List<*>)?.mapNotNull { it as? String } ?: emptyList(),
                active = data["active"] as? Boolean ?: false
            )
            if (!entry.active || entry.question.isEmpty() || entry.answer.isEmpty()) {
                return@mapNotNull null
            }
            val matched = entry.keywords.count { it in tokens }
            if (matched <= 0) return@mapNotNull null
            entry to matched
        }.sortedByDescending { (_, matched) -> matched }
        return QaSearchOutcome(entries = rerankAnswers(question, scored.map { (entry, _) -> entry }))
    }

    // Fix 253: AI rerank (bayan/topic-pack) — when the AI is on and
    // available, Gemini orders the stored answers best-first for the
    // question (best ahadith + waqiat first for a bayan topic). It only
    // orders stored entries, never writes text. Any failure keeps the
    // keyword order; items the AI leaves out stay at the end.
    private suspend fun rerankAnswers(question: String, entries: List<QaEntry>): List<QaEntry> {
        if (entries.size < 2 || !GeminiBookSuggest.isAvailable()) return entries
        val config = runCatching { QaConfigStore.fetch(context) }.getOrDefault(QaConfig())
        if (!config.aiEnabled) return entries
        val orderedIds = GeminiBookSuggest.rerankIds(
            question,
            entries.map { it.id to it.question },
            config.aiTopicInstruction
        )
        if (orderedIds.isEmpty()) return entries
        val byId = entries.associateBy { it.id }
        val ranked = orderedIds.mapNotNull { byId[it] }
        if (ranked.isEmpty()) return entries
        val leftOut = entries.filter { it.id !in orderedIds.toSet() }
        return ranked + leftOut
    }

    /**
     * Logs a question nobody could answer yet — question text only, no
     * identity — so the owners see what to add next. Best effort: a logging
     * failure must never block the answer screen.
     */
    suspend fun logUnanswered(question: String) {
        runCatching {
            val logId = "qa_" + System.currentTimeMillis()
            firestore.collection("qa_unanswered").document(logId).set(
                mapOf(
                    "questionText" to question.take(500),
                    "askedAtMillis" to System.currentTimeMillis()
                )
            ).await()
        }
    }
}
