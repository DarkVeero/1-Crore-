package com.example.qa

import android.content.Context
import com.example.R
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.tasks.await

// Fix 253 (Ask backend config, 2 Dec 2026): behaviour that used to need
// an app update now lives in Firestore (qa_config/main) — the owner
// changes it from the backend and every user gets it with no update.
// The app reads it once and caches it for an hour; when the doc is
// missing (or a field is blank) the built-in defaults below apply, so
// the app never depends on the config existing.
// Rules (qa_config): signed-in users may read; only the 2 owner emails
// may write — users can never change the behaviour themselves.

// Built-in fallbacks — used whenever the config doc/field is missing.
private const val DEFAULT_AI_BOOK_INSTRUCTION = "You help students of the 8-year Dars-e-Nizami course " +
    "(Jamia-tul-Madinah, Dawat-e-Islami) find the right book. " +
    "Reply with ONLY a JSON array of up to 3 exact book titles from the " +
    "Dars-e-Nizami syllabus most likely to contain what the user wants, " +
    "best first. " +
    // Fix 295 (owner 4 Dec 2026 — "AI ko saara kuch samjha do"):
    // boys and girls are separate — a request for boys' books must
    // never return a girls' book, and vice versa; with no audience
    // asked, both are shown as before. (The live rule is the same
    // sentence in qa_config/main.aiBookInstruction — the cloud field
    // wins over this default whenever it is non-blank, so the cloud
    // field needs the same sentence for the rule to take effect.)
    "Boys and girls are separate: if the request asks for boys' books, " +
    "give boys' books only — never a girls' book; if it asks for girls' " +
    "books, give girls' books only — never a boys' book. If the request " +
    "asks for neither, show both as before. " +
    "If no book fits, reply with []. No explanation, no other text."
private const val DEFAULT_AI_TOPIC_INSTRUCTION = "You help a student preparing a bayan (speech) or " +
    "script from Dawat-e-Islami books. The user asks for material on a topic. " +
    "Below are stored questions (each with an ID). Reply with ONLY a JSON " +
    "array of the IDs of the entries most useful for this topic, best first. " +
    "Pick only from the given IDs — never invent one. If none fits, reply with []. " +
    "No explanation, no other text."
// Fix 294 (Book Finder topic button, owner 4 Dec 2026 — "AI ko achhe
// se samjha dena, guide kar dena"): the topic rerank instruction.
// Rank first the books whose SUBJECT is the topic; a book that merely
// mentions the topic word in passing ranks last; books on a different
// topic are left out entirely. The rerank only ORDERS stored books —
// it never writes text and never invents an ID.
private const val DEFAULT_AI_BOOK_TOPIC_INSTRUCTION = "You help students of the 8-year Dars-e-Nizami course " +
    "(Jamia-tul-Madinah, Dawat-e-Islami) browse books on ONE topic (the topic is in <user_request> below). " +
    "Below are stored books (each with an ID and a title). Reply with ONLY a JSON array of the IDs of the books " +
    "whose SUBJECT is this topic, best first. Rank first the books that are ABOUT this topic; a book that merely " +
    "mentions the topic word in passing ranks last; leave out books on a different topic entirely. " +
    "Pick only from the given IDs — never invent one. If none fits, reply with []. " +
    "No explanation, no other text."
private const val DEFAULT_EMPTY_STATE_TEXT = "We will add this answer soon, اِنْ شَاءَ اللّٰہ."
private const val DEFAULT_SHARE_LABEL = "Share to your bro"
private const val DEFAULT_WEBSITE_BUTTON_TEXT = "Coming Soon"
private const val DEFAULT_WEBSITE_URL = ""

data class QaConfig(
    val aiEnabled: Boolean = true,
    val aiBookInstruction: String = DEFAULT_AI_BOOK_INSTRUCTION,
    val aiTopicInstruction: String = DEFAULT_AI_TOPIC_INSTRUCTION,
    // Fix 294: the Book Finder topic rerank instruction (qa_config
    // field "aiBookTopicInstruction" — owner-editable, no app update).
    val aiBookTopicInstruction: String = DEFAULT_AI_BOOK_TOPIC_INSTRUCTION,
    val emptyStateText: String = DEFAULT_EMPTY_STATE_TEXT,
    val shareLabel: String = DEFAULT_SHARE_LABEL,
    val languages: List<String> = listOf("ur", "en", "ar"),
    // Fix 260 (AK Qurbat website button, 3 Dec 2026): the small pill at
    // the card's top-right. Text + link come from the cloud so the owner
    // flips "Coming Soon" to "Visit akqurbat.com" with no app update.
    val websiteButtonText: String = DEFAULT_WEBSITE_BUTTON_TEXT,
    val websiteUrl: String = DEFAULT_WEBSITE_URL
)

object QaConfigStore {
    private const val CONFIG_DOC_ID = "main"
    private const val CACHE_TTL_MILLIS = 60L * 60L * 1000L // 1 hour

    @Volatile
    private var cached: QaConfig? = null

    @Volatile
    private var cachedAtMillis: Long = 0L

    /**
     * Reads qa_config/main (cached for an hour). Any failure — no doc,
     * no network, no permission — returns the built-in defaults, never
     * throws, so the app works exactly as before.
     */
    suspend fun fetch(context: Context): QaConfig {
        val now = System.currentTimeMillis()
        cached?.let { if (now - cachedAtMillis < CACHE_TTL_MILLIS) return it }
        val loaded = try {
            val firestore = FirebaseFirestore.getInstance(
                context.applicationContext.getString(R.string.firestore_database_id)
            )
            val doc = firestore.collection("qa_config").document(CONFIG_DOC_ID).get().await()
            val data = doc.data
            if (data == null) {
                QaConfig()
            } else {
                QaConfig(
                    aiEnabled = data["aiEnabled"] as? Boolean ?: true,
                    aiBookInstruction = (data["aiBookInstruction"] as? String)
                        ?.takeIf { it.isNotBlank() } ?: DEFAULT_AI_BOOK_INSTRUCTION,
                    aiTopicInstruction = (data["aiTopicInstruction"] as? String)
                        ?.takeIf { it.isNotBlank() } ?: DEFAULT_AI_TOPIC_INSTRUCTION,
                    aiBookTopicInstruction = (data["aiBookTopicInstruction"] as? String)
                        ?.takeIf { it.isNotBlank() } ?: DEFAULT_AI_BOOK_TOPIC_INSTRUCTION,
                    emptyStateText = (data["emptyStateText"] as? String)
                        ?.takeIf { it.isNotBlank() } ?: DEFAULT_EMPTY_STATE_TEXT,
                    shareLabel = (data["shareLabel"] as? String)
                        ?.takeIf { it.isNotBlank() } ?: DEFAULT_SHARE_LABEL,
                    languages = (data["languages"] as? List<*>)
                        ?.mapNotNull { it as? String }
                        ?.filter { it.isNotBlank() }
                        ?.takeIf { it.isNotEmpty() } ?: listOf("ur", "en", "ar"),
                    websiteButtonText = (data["websiteButtonText"] as? String)
                        ?.takeIf { it.isNotBlank() } ?: DEFAULT_WEBSITE_BUTTON_TEXT,
                    websiteUrl = (data["websiteUrl"] as? String)
                        ?.takeIf { it.isNotBlank() } ?: DEFAULT_WEBSITE_URL
                )
            }
        } catch (e: Exception) {
            // Fix 277 (B-NEW-19): a FAILED fetch is NOT cached and does
            // NOT fall back to aiEnabled=true. Before, the catch returned
            // QaConfig() (AI on) and cached it for an hour — a transient
            // failure both delayed owner config edits and silently
            // re-enabled AI rerank even when the owner had turned it off.
            // Now the failure returns AI-off and leaves the cache alone,
            // so the next fetch retries the cloud immediately.
            return QaConfig(aiEnabled = false)
        }
        cached = loaded
        cachedAtMillis = now
        return loaded
    }
}
