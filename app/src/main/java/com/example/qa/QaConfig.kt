package com.example.qa

import android.content.Context
import com.example.R
import com.example.data.BackupCodec
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import java.util.Locale
import kotlinx.coroutines.withTimeoutOrNull

// Fix 253 (Ask backend config, 2 Dec 2026): behaviour that used to need
// an app update now lives in Firestore (qa_config/main) — the owner
// changes it from the backend and every user gets it with no update.
// The app reads it once and caches it for an hour; when the doc is
// missing (or a field is blank) the built-in defaults below apply, so
// the app never depends on the config existing.
// Rules (qa_config): signed-in users may read; only the 2 owner emails
// may write — users can never change the behaviour themselves.

// Built-in fallbacks — used whenever the config doc/field is missing.
// Fix 301 (AI search stage 2, owner 4 Dec 2026 — guide §3c BOOK_MISS):
// the user may ask in Urdu script, Roman Urdu or English — understand
// the MEANING, not the script. (The live rule is the same text in
// qa_config/main.aiBookInstruction — the cloud field wins over this
// default whenever it is non-blank, so the cloud field needs the same
// text for the rule to take effect.)
private const val DEFAULT_AI_BOOK_INSTRUCTION = "You help students of the 8-year Dars-e-Nizami course " +
    "(Jamia-tul-Madinah, Dawat-e-Islami) find the right book. " +
    "The user may ask in Urdu script, Roman Urdu, or English — understand " +
    "the MEANING of the request, not its script or language. " +
    "Reply with ONLY a JSON array of up to 3 exact book titles from the " +
    "Dars-e-Nizami syllabus most likely to contain what the user wants, " +
    "best first. " +
    // Fix 295 (owner 4 Dec 2026 — "AI ko saara kuch samjha do"):
    // boys and girls are separate — a request for boys' books must
    // never return a girls' book, and vice versa; with no audience
    // asked, both are shown as before.
    "Boys and girls are separate: if the request asks for boys' books, " +
    "give boys' books only — never a girls' book; if it asks for girls' " +
    "books, give girls' books only — never a boys' book. If the request " +
    "asks for neither, show both as before. " +
    "If no book fits, reply with []. No explanation, no other text."
// Fix 301 (guide §3b ASK_RERANK): the Ask search rerank instruction —
// it replaces the old bayan-only wording for search use. The user may
// ask in any of the three scripts; the AI understands the MEANING and
// orders STORED questions best-first. It never writes text and never
// invents an ID.
private const val DEFAULT_AI_TOPIC_INSTRUCTION = "You help students of the 8-year Dars-e-Nizami course " +
    "(Jamia-tul-Madinah, Dawat-e-Islami) find the right stored answer. " +
    "The user may ask in Urdu script, Roman Urdu, or English — " +
    "understand the MEANING, not the script. " +
    "Below are stored questions (each with an ID). " +
    "Reply with ONLY a JSON array of the IDs of the entries that best " +
    "answer the request, best first. " +
    "Pick only from the given IDs — never invent one. If none fits, reply with []. " +
    "No explanation, no other text."
// Fix 301 (guide §3a ASK_FIND): Stage 2a — Gemini understands the raw
// query (any script) and returns search terms in all three scripts +
// the IDs of the given items that best answer it. Terms feed a second
// keyword pass; ids only ever name given items.
private const val DEFAULT_AI_ASK_FIND_INSTRUCTION = "You help students of the 8-year Dars-e-Nizami course " +
    "(Jamia-tul-Madinah, Dawat-e-Islami) find the right stored answer. " +
    "The user may ask in Urdu script, Roman Urdu, or English — " +
    "understand the MEANING of the request, not its script or language. " +
    "First read the request and work out: the topic, the book it may come from, " +
    "the darja/year if any, and the type (question, notes, sharh, past paper). " +
    "Reply with ONLY a JSON object with two keys: \"terms\": an array of up to 8 " +
    "search terms for the request, in Urdu script, Roman Urdu and English forms " +
    "(for example \"wuzu\", \"وضو\", \"ablution\"), best first; \"ids\": an array of " +
    "the IDs of the stored entries below that best answer this request, best first. " +
    "Pick IDs only from the list given — never invent one. " +
    "If nothing fits, reply with {\"terms\": [], \"ids\": []}. " +
    "No explanation, no other text."
// Fix 294 (Book Finder topic button, owner 4 Dec 2026 — "AI ko achhe
// se samjha dena, guide kar dena"): the topic rerank instruction.
// Rank first the books whose SUBJECT is the topic; a book that merely
// mentions the topic word in passing ranks last; books on a different
// topic are left out entirely. The rerank only ORDERS stored books —
// it never writes text and never invents an ID.
// Fix 301 (guide §3d): the topic may be asked in any of the three
// scripts — understand the MEANING, not the script.
private const val DEFAULT_AI_BOOK_TOPIC_INSTRUCTION = "The user may ask in Urdu script, Roman Urdu, or English — understand the MEANING of the topic, not its script. " +
    "You help students of the 8-year Dars-e-Nizami course " +
    "(Jamia-tul-Madinah, Dawat-e-Islami) browse books on ONE topic (the topic is in <user_request> below). " +
    "Below are stored books (each with an ID and a title). Reply with ONLY a JSON array of the IDs of the books " +
    "whose SUBJECT is this topic, best first. Rank first the books that are ABOUT this topic; a book that merely " +
    "mentions the topic word in passing ranks last; leave out books on a different topic entirely. " +
    "Pick only from the given IDs — never invent one. If none fits, reply with []. " +
    "No explanation, no other text."
// Fix 302 (book rerank, owner 4 Dec 2026): rerankBooks used to pass the
// TITLE-oriented aiBookInstruction to rerankIds ("reply with exact book
// titles") — titles are not doc IDs, so the rerank was a no-op. This
// ID-oriented instruction orders STORED books by ID; suggestTitles keeps
// the title-oriented one. (The live text is the same in
// qa_config/main.aiBookRerankInstruction — the cloud field wins over this
// default whenever it is non-blank.)
private const val DEFAULT_AI_BOOK_RERANK_INSTRUCTION = "You help students of the 8-year Dars-e-Nizami course " +
    "(Jamia-tul-Madinah, Dawat-e-Islami) find the right book. " +
    "The user may ask in Urdu script, Roman Urdu, or English — understand " +
    "the MEANING of the request, not its script or language. " +
    "Below are stored books (each with an ID and a title). " +
    "Reply with ONLY a JSON array of the IDs of the books that best match " +
    "the request, best first. " +
    "Pick only from the given IDs — never invent one. If none fits, reply with []. " +
    "No explanation, no other text."
private const val DEFAULT_EMPTY_STATE_TEXT = "We will add this answer soon, اِنْ شَاءَ اللّٰهُ."
private const val DEFAULT_SHARE_LABEL = "Share to your bro"
private const val DEFAULT_WEBSITE_BUTTON_TEXT = "Coming Soon"
private const val DEFAULT_WEBSITE_URL = ""

data class QaConfig(
    val aiEnabled: Boolean = true,
    val aiBookInstruction: String = DEFAULT_AI_BOOK_INSTRUCTION,
    // Fix 302: the ID-oriented book rerank instruction (qa_config field
    // "aiBookRerankInstruction" — owner-editable, no app update).
    val aiBookRerankInstruction: String = DEFAULT_AI_BOOK_RERANK_INSTRUCTION,
    val aiTopicInstruction: String = DEFAULT_AI_TOPIC_INSTRUCTION,
    // Fix 301: Stage 2a instruction (qa_config field
    // "aiAskFindInstruction" — owner-editable, no app update).
    val aiAskFindInstruction: String = DEFAULT_AI_ASK_FIND_INSTRUCTION,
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

/**
 * Round 6 Area C (P3): runCatching that never swallows
 * cancellation. Plain runCatching catches CancellationException
 * too, so a cancelled search/config fetch "failed soft" and the
 * caller kept running (more fetches, state writes) in a dead
 * scope. Every soft-failure wrap in BookRepository/QaConfig goes
 * through here; real failures still come back as Result.failure.
 */
internal suspend fun <T> runCatchingCancellable(block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

/**
 * Round 12 Area C (P3-6): a TTL cache entry is fresh only when
 * its age is in [0, ttl). A backwards clock jump made the age
 * negative, which the old `age < ttl` check read as fresh —
 * the entry then stayed "fresh" until the clock caught back
 * up past cachedAt + ttl.
 */
internal fun isCacheFresh(cachedAtMillis: Long, nowMillis: Long, ttlMillis: Long): Boolean =
    (nowMillis - cachedAtMillis) in 0 until ttlMillis

/**
 * Round 17 Area C (P3): aiEnabled fails CLOSED on a malformed
 * value. Absent/null keeps the legacy default (AI on); a
 * present non-Boolean ("false", 0, a list — a console typo)
 * used to read as `?: true`, silently re-enabling AI the
 * owner meant to switch off.
 */
internal fun parseAiEnabled(data: Map<String, Any?>): Boolean {
    // Round 42 Area C (F5): ai_enabled read too,
    // first present (canonical first) wins.
    // Round 57: the kebab twin ai-enabled too,
    // like every other key (parseQaConfigData).
    for (key in listOf(
        "aiEnabled", "ai_enabled", "ai-enabled",
        // Round 58 Area C (F11):
        // enableAi / ai / geminiEnabled
        // name the same switch (first
        // present wins, malformed still
        // fails closed).
        "enableAi",
        // Round 59 Area A F1: the snake/kebab
        // twins of enableAi / geminiEnabled —
        // an explicit OFF written enable_ai /
        // gemini-enabled was ignored and AI
        // failed OPEN. First present wins,
        // canonical first, malformed still
        // fails closed.
        "enable_ai", "enable-ai",
        "ai", "geminiEnabled",
        "gemini_enabled", "gemini-enabled",
        // Round 59 Area C (F11): useAi
        // names the same switch.
        "useAi", "use_ai", "use-ai",
        // Round 60 Area A F2: enableAI /
        // aiEnable / ai_on / gemini name the
        // same switch — an explicit OFF
        // written under any of them was
        // ignored and AI failed OPEN.
        "enableAI", "aiEnable",
        "ai_on", "ai-on", "gemini",
        // Round 60 Area C (F11): aiOn /
        // geminiOn / enableGemini /
        // ai_switch name the same switch
        // — an explicit OFF under any of
        // them failed OPEN.
        "aiOn", "geminiOn", "gemini_on",
        "gemini-on", "enableGemini",
        "enable_gemini", "enable-gemini",
        "ai_switch", "aiSwitch",
        "ai-switch",
        // Round 61 Area A F7: useGemini /
        // aiActive / AIEnabled name the same
        // switch (snake/kebab twins too) —
        // an explicit OFF under any of them
        // was ignored and AI failed OPEN.
        "useGemini", "use_gemini",
        "use-gemini", "aiActive",
        "ai_active", "ai-active",
        "AIEnabled", "geminiActive",
        "gemini_active", "gemini-active",
        // Round 61 Area C (F11):
        // allowAi / allowGemini /
        // aiFlag / geminiFlag name the
        // same switch (snake/kebab
        // twins too) — an explicit OFF
        // under any of them failed
        // OPEN.
        "allowAi", "allow_ai", "allow-ai",
        "allowGemini", "allow_gemini",
        "allow-gemini", "aiFlag",
        "ai_flag", "ai-flag",
        "geminiFlag", "gemini_flag",
        "gemini-flag",
        // Round 62 Area A F9: useAI /
        // isAiEnabled / aiToggle / AI /
        // Gemini / allowAI / gemini_switch /
        // ai_allowed name the same switch
        // (snake/kebab twins too) — an
        // explicit OFF under any of them
        // was ignored and AI failed OPEN.
        "useAI", "isAiEnabled",
        "is_ai_enabled", "is-ai-enabled",
        "aiToggle", "ai_toggle",
        "ai-toggle", "AI", "Gemini",
        "allowAI", "gemini_switch",
        "geminiSwitch", "gemini-switch",
        "ai_allowed", "aiAllowed",
        "ai-allowed",
        // Round 63 Area A F8: isAIEnabled /
        // isGeminiEnabled / geminiToggle /
        // ai_enable / geminiAllowed /
        // AiEnabled name the same switch
        // (snake/kebab twins too) — an
        // explicit OFF under any of them
        // was ignored and AI failed OPEN.
        "isAIEnabled", "isGeminiEnabled",
        "is_gemini_enabled",
        "is-gemini-enabled", "geminiToggle",
        "gemini_toggle", "gemini-toggle",
        "ai_enable", "ai-enable",
        "geminiAllowed", "gemini_allowed",
        "gemini-allowed", "AiEnabled",
        // Round 64 Area A F3: aiFeature /
        // aiMode / aiStatus / showAi /
        // askAi / aiAsk name the same
        // switch (snake/kebab twins
        // too) — an explicit OFF under
        // any of them failed OPEN.
        // Canonical still wins first;
        // malformed still fails closed.
        "aiFeature", "ai_feature",
        "ai-feature", "aiMode", "ai_mode",
        "ai-mode", "aiStatus", "ai_status",
        "ai-status", "showAi", "show_ai",
        "show-ai", "askAi", "ask_ai",
        "ask-ai", "aiAsk", "ai_ask",
        "ai-ask"
    )) {
        if (data.containsKey(key) && data[key] != null) {
            return data[key] as? Boolean ?: false
        }
    }
    // Round 63 Area C (F11): inverse
    // switches — aiDisabled /
    // geminiDisabled / aiOff /
    // geminiOff (snake/kebab twins
    // too) name the same switch
    // inverted: true is OFF, false
    // is ON, a malformed value
    // fails closed. A canonical
    // positive key above still wins
    // (first present, canonical
    // first — geminiToggle /
    // isGeminiEnabled included).
    for (key in listOf(
        "aiDisabled", "ai_disabled",
        "ai-disabled",
        "geminiDisabled",
        "gemini_disabled",
        "gemini-disabled", "aiOff",
        "ai_off", "ai-off",
        "geminiOff", "gemini_off",
        "gemini-off",
        // Round 64 Area A F3: disable /
        // blocked / hidden / no /
        // suspended / paused / stopped
        // inverse twins (snake/kebab
        // too): true is OFF, false is
        // ON, malformed fails closed;
        // canonical positive above
        // still wins.
        "disableAi", "disable_ai",
        "disable-ai", "disableGemini",
        "disable_gemini",
        "disable-gemini", "aiBlocked",
        "ai_blocked", "ai-blocked",
        "geminiBlocked", "gemini_blocked",
        "gemini-blocked", "aiHidden",
        "ai_hidden", "ai-hidden",
        "hideAi", "hide_ai", "hide-ai",
        "noAi", "no_ai", "no-ai",
        "aiSuspended", "ai_suspended",
        "ai-suspended", "aiPaused",
        "ai_paused", "ai-paused",
        "aiStopped", "ai_stopped",
        "ai-stopped",
        // Round 64 Area C (F6):
        // isAiDisabled /
        // isGeminiDisabled /
        // aiInactive / geminiInactive
        // / noGemini inverse twins
        // (disableAi / disableGemini
        // / noAi already read):
        // true is OFF, false is ON,
        // malformed fails closed;
        // canonical positive above
        // still wins.
        "isAiDisabled", "is_ai_disabled", "is-ai-disabled",
        "isGeminiDisabled", "is_gemini_disabled", "is-gemini-disabled",
        "aiInactive", "ai_inactive", "ai-inactive",
        "geminiInactive", "gemini_inactive", "gemini-inactive",
        "noGemini", "no_gemini", "no-gemini"
    )) {
        if (data.containsKey(key) &&
            data[key] != null
        ) {
            val value = data[key] as? Boolean
                ?: return false
            return !value
        }
    }
    return true
}

/** Round 42 Area C (F5): language alias table.
 * Round 46 Area C: Locale.ROOT — a Turkish
 * default locale lowercased ENGLISH/ARABIC to
 * englısh/arabıc and the language dropped.
 * Round 47 Area C: ONE region-strip alias
 * judge for config and import — the region /
 * script suffix strips FIRST, then the base
 * alias canonicalises, so english-us /
 * urdu-pk / arabic-sa (and underscore twins)
 * read en/ur/ar on both sides. Before, the
 * config side dropped english-us whole (base
 * "english" was no code) and the import side
 * stored "english" / "urdu" / "arabic"
 * non-canonical. */
internal fun canonicalLanguageCode(raw: String): String? {
    // Round 48 Area C: the base is the first
    // TOKEN, not the text before a hyphen --
    // "English (US)" and "english/us" carried
    // their region in parens / after a slash
    // and dropped whole on config and stored
    // non-canonical on import. Urdu-script
    // names canonicalise too (\u0627\u0631\u062f\u0648 /
    // \u0627\u0646\u06af\u0631\u06cc\u0632\u06cc /
    // \u0639\u0631\u0628\u06cc), airaab folded
    // like every other search-side judge.
    val tokens = com.example.data.local
        .stripArabicDiacritics(
            raw.trim().lowercase(Locale.ROOT)
        ).split(Regex("[^\\p{L}\\p{N}]+"))
        .filter { it.isNotEmpty() }
        // Round 53 Area C (F3): romanised /
        // romanized urdu is roman urdu —
        // the pair judge below only knew
        // the short form.
        .map {
            if (it == "romanised" ||
                it == "romanized"
            ) {
                "roman"
            } else {
                it
            }
        }
    // Round 50 Area C (F5): a language-word
    // prefix names the language after it —
    // اللغة العربية (folded اللغہ العربیہ)
    // dropped whole on config (sole entry =
    // empty picker) and stored non-canonical
    // on import, and زبان اردو likewise,
    // while اردو زبان already read ur. The
    // prefix drops and the next token judges.
    // Round 52 Area C (F3): "medium roman urdu"
    // / "in roman urdu" (three tokens) and
    // "medium of instruction urdu" name the
    // language like the two-token forms — but
    // ONLY these exact shapes: "in urdu class"
    // (content after the language) still reads
    // null, the Round 51 guard.
    if (tokens.size == 3 &&
        tokens[0] in setOf("medium", "in") &&
        ((tokens[1] == "roman" &&
            tokens[2] == "urdu") ||
            (tokens[1] == "\u0631\u0648\u0645\u0646" &&
                tokens[2] == "\u0627\u0631\u062f\u0648"))
    ) {
        return "ur"
    }
    val effective = when {
        // Round 52 Area C (F3): medium of
        // instruction <language> — the exact
        // three-word prefix drops, the language
        // after it judges (roman urdu included
        // via the pair check below).
        (tokens.size == 4 ||
            (tokens.size == 5 &&
                tokens[3] == "roman" &&
                tokens[4] == "urdu")) &&
            tokens[0] == "medium" &&
            tokens[1] == "of" &&
            tokens[2] == "instruction" ->
            tokens.drop(3)
        // Round 53 Area C (F3): "language of
        // instruction urdu" drops its exact
        // three-word prefix like the medium
        // form; "medium language urdu" its
        // two-word prefix. Exact shapes only
        // — content after the language still
        // reads null.
        (tokens.size == 4 ||
            (tokens.size == 5 &&
                tokens[3] == "roman" &&
                tokens[4] == "urdu")) &&
            tokens[0] == "language" &&
            tokens[1] == "of" &&
            // Round 57 Area C (F6):
            // language of teaching drops
            // like language of instruction.
            // Round 58 Area C (F11):
            // language of education /
            // language of study likewise.
            (tokens[2] == "instruction" ||
                tokens[2] == "teaching" ||
                tokens[2] == "education" ||
                // Round 59 Area C (F11):
                // language of learning.
                tokens[2] == "learning" ||
                tokens[2] == "study") ->
            tokens.drop(3)
        // Round 58 Area C (F11): medium of
        // teaching drops like medium of
        // instruction above.
        (tokens.size == 4 ||
            (tokens.size == 5 &&
                tokens[3] == "roman" &&
                tokens[4] == "urdu")) &&
            tokens[0] == "medium" &&
            tokens[1] == "of" &&
            // Round 59 Area C (F11):
            // medium of education /
            // medium of learning drop
            // like medium of teaching.
            (tokens[2] == "teaching" ||
                tokens[2] == "education" ||
                tokens[2] == "learning" ||
                // Round 60 Area C (F11):
                // medium of study / medium of
                // schooling drop likewise.
                tokens[2] == "study" ||
                tokens[2] == "schooling") ->
            tokens.drop(3)
        (tokens.size == 3 ||
            (tokens.size == 4 &&
                tokens[2] == "roman" &&
                tokens[3] == "urdu")) &&
            tokens[0] == "medium" &&
            tokens[1] == "language" ->
            tokens.drop(2)
        // Round 54 Area C (F3): teaching
        // language / language medium (the
        // reversed medium language), and
        // the Urdu/Arabic medium-of-
        // instruction prefixes ذریعہ تعلیم /
        // لغة التعليم (folded ذریعہ تعلیم /
        // لغہ التعلیم) drop exactly, like
        // the forms above — content after
        // the language still reads null.
        (tokens.size == 3 ||
            (tokens.size == 4 &&
                tokens[2] == "roman" &&
                tokens[3] == "urdu")) &&
            ((tokens[0] == "teaching" &&
                tokens[1] == "language") ||
                (tokens[0] == "language" &&
                    tokens[1] == "medium") ||
                // Round 55 Area C (F6):
                // instruction language /
                // instruction medium /
                // teaching medium, and Roman
                // zariya taleem, name the
                // language the same way.
                (tokens[0] == "instruction" &&
                    (tokens[1] == "language" ||
                        tokens[1] == "medium")) ||
                (tokens[0] == "teaching" &&
                    tokens[1] == "medium") ||
                // Round 56 Area C (F6):
                // instructional language /
                // instructional medium.
                (tokens[0] == "instructional" &&
                    (tokens[1] == "language" ||
                        tokens[1] == "medium")) ||
                // Round 57 Area C (F6):
                // educational medium, and
                // zariya taaleem spelling.
                (tokens[0] == "educational" &&
                    tokens[1] == "medium") ||
                // Round 58 Area C (F11):
                // educational language /
                // study language, and
                // zarie-taleem, name the
                // language the same way.
                (tokens[0] == "educational" &&
                    tokens[1] == "language") ||
                (tokens[0] == "study" &&
                    tokens[1] == "language") ||
                (tokens[0] == "zarie" &&
                    (tokens[1] == "taleem" ||
                        tokens[1] == "taaleem")) ||
                (tokens[0] == "zariya" &&
                    (tokens[1] == "taleem" ||
                        tokens[1] == "taaleem")) ||
                // Round 59 Area C (F11):
                // school language / class
                // language, and wasila
                // taleem, name the language
                // the same way.
                ((tokens[0] == "school" ||
                    tokens[0] == "class") &&
                    tokens[1] == "language") ||
                // Round 60 Area C (F11):
                // schooling / course /
                // curriculum / textbook /
                // learning / education
                // language, and study /
                // learning / school / class
                // medium, name the language.
                ((tokens[0] == "schooling" ||
                    tokens[0] == "course" ||
                    tokens[0] == "curriculum" ||
                    tokens[0] == "textbook" ||
                    tokens[0] == "learning" ||
                    tokens[0] == "education") &&
                    tokens[1] == "language") ||
                ((tokens[0] == "study" ||
                    tokens[0] == "learning" ||
                    tokens[0] == "school" ||
                    tokens[0] == "class") &&
                    tokens[1] == "medium") ||
                ((tokens[0] == "wasila" ||
                    tokens[0] == "waseela") &&
                    (tokens[1] == "taleem" ||
                        tokens[1] ==
                        "taaleem"))) ->
            tokens.drop(2)
        // Round 59 Area C (F11):
        // taleem ka zariya <language>
        // drops its exact three-word
        // prefix (roman urdu tail too).
        (tokens.size == 4 ||
            (tokens.size == 5 &&
                tokens[3] == "roman" &&
                tokens[4] == "urdu")) &&
            (tokens[0] == "taleem" ||
                tokens[0] == "taaleem") &&
            tokens[1] == "ka" &&
            (tokens[2] == "zariya" ||
                tokens[2] == "zarie" ||
                tokens[2] == "wasila" ||
                tokens[2] == "waseela") ->
            tokens.drop(3)
        // Round 61 Area C (F11):
        // taleemi zuban <language>
        // drops its exact two-word
        // prefix (roman urdu tail too);
        // content after still null.
        (tokens.size == 3 ||
            (tokens.size == 4 &&
                tokens[2] == "roman" &&
                tokens[3] == "urdu")) &&
            tokens[0] == "taleemi" &&
            (tokens[1] == "zuban" ||
                tokens[1] == "zabaan") ->
            tokens.drop(2)
        // Round 62 Area C (F11):
        // تعلیمی زبان <language> drops
        // its exact two-word prefix
        // (roman urdu / رومن اردو tail
        // too); content after still
        // null.
        (tokens.size == 3 ||
            (tokens.size == 4 &&
                ((tokens[2] == "roman" &&
                    tokens[3] == "urdu") ||
                    (tokens[2] ==
                        "\u0631\u0648\u0645\u0646" &&
                        tokens[3] ==
                        "\u0627\u0631\u062f\u0648")))) &&
            tokens[0] ==
            "\u062a\u0639\u0644\u06cc\u0645\u06cc" &&
            tokens[1] ==
            "\u0632\u0628\u0627\u0646" ->
            tokens.drop(2)
        // Round 60 Area C (F11):
        // taleem ki zuban <language>
        // drops its exact three-word
        // prefix (roman urdu tail too).
        (tokens.size == 4 ||
            (tokens.size == 5 &&
                tokens[3] == "roman" &&
                tokens[4] == "urdu")) &&
            (tokens[0] == "taleem" ||
                tokens[0] == "taaleem") &&
            tokens[1] == "ki" &&
            (tokens[2] == "zuban" ||
                tokens[2] == "zabaan") ->
            tokens.drop(3)
        // Round 56 Area C (F6):
        // zariya-e-taleem <language> — the
        // izafat e rides between, exact
        // shape only (roman urdu tail too).
        (tokens.size == 4 ||
            (tokens.size == 5 &&
                tokens[3] == "roman" &&
                tokens[4] == "urdu")) &&
            (tokens[0] == "zariya" ||
                // Round 58 Area C (F11):
                // wasila-e-taleem likewise.
                tokens[0] == "wasila" ||
                tokens[0] == "waseela") &&
            tokens[1] == "e" &&
            // Round 57 Area C (F6):
            // zariya-e-taaleem spelling.
            (tokens[2] == "taleem" ||
                tokens[2] == "taaleem") ->
            tokens.drop(3)
        // Round 55 Area C (F6): the
        // Urdu/Arabic prefix before رومن
        // اردو (four tokens) drops too —
        // ذریعہ تعلیم رومن اردو read null
        // while ذریعہ تعلیم اردو read ur.
        (tokens.size == 3 ||
            (tokens.size == 4 &&
                tokens[2] ==
                "\u0631\u0648\u0645\u0646" &&
                tokens[3] ==
                "\u0627\u0631\u062f\u0648")) &&
            ((tokens[0] ==
                "\u0630\u0631\u06cc\u0639\u06c1" &&
                tokens[1] ==
                "\u062a\u0639\u0644\u06cc\u0645") ||
                // Round 56 Area C (F6):
                // ذریعہء تعلیم (hamza form,
                // folded or not) and
                // لغة التدريس (folded
                // لغہ التدریس) name the
                // language the same way.
                (tokens[0] ==
                    "\u0630\u0631\u06cc\u0639\u06c1\u0621" &&
                    tokens[1] ==
                    "\u062a\u0639\u0644\u06cc\u0645") ||
                (tokens[0] ==
                    "\u0644\u063a\u06c1" &&
                    tokens[1] ==
                    "\u0627\u0644\u062a\u062f\u0631\u06cc\u0633") ||
                (tokens[0] ==
                    "\u0644\u063a\u06c1" &&
                    tokens[1] ==
                    "\u0627\u0644\u062a\u0639\u0644\u06cc\u0645") ||
                // Round 57 Area C (F6):
                // وسيلة التعليم (folded
                // وسیلہ التعلیم) and
                // لغة الدراسة (folded
                // لغہ الدراسہ) name the
                // language the same way.
                (tokens[0] ==
                    "\u0648\u0633\u06cc\u0644\u06c1" &&
                    tokens[1] ==
                    "\u0627\u0644\u062a\u0639\u0644\u06cc\u0645") ||
                (tokens[0] ==
                    "\u0644\u063a\u06c1" &&
                    tokens[1] ==
                    "\u0627\u0644\u062f\u0631\u0627\u0633\u06c1") ||
                // Round 58 Area C (F11):
                // وسيلة التدريس (folded
                // وسیلہ التدریس) and
                // لغة المدرسة (folded
                // لغہ المدرسہ) name the
                // language the same way.
                (tokens[0] ==
                    "\u0648\u0633\u06cc\u0644\u06c1" &&
                    tokens[1] ==
                    "\u0627\u0644\u062a\u062f\u0631\u06cc\u0633") ||
                (tokens[0] ==
                    "\u0644\u063a\u06c1" &&
                    tokens[1] ==
                    "\u0627\u0644\u0645\u062f\u0631\u0633\u06c1")) ->
            tokens.drop(2)
        // Round 51 Area C (F3): zuban-e-urdu
        // — the izafat e drops with zuban
        // (judged before the bare prefix).
        tokens.size >= 3 &&
            tokens[0] in setOf("zuban", "zabaan") &&
            tokens[1] == "e" -> tokens.drop(2)
        tokens.size >= 2 &&
            tokens[0] in setOf(
                "\u0627\u0644\u0644\u063a\u06c1",
                "\u0644\u063a\u06c1",
                "\u0632\u0628\u0627\u0646",
                // Round 51 Area C (F3): لسان /
                // اللسان names the language
                // after it like زبان (لسان اردو
                // read null).
                "\u0644\u0633\u0627\u0646",
                "\u0627\u0644\u0644\u0633\u0627\u0646",
                // Round 52 Area C (F3): ژبه
                // (Pashto "language", folded
                // ژبہ) names the language after
                // it — ژبه پښتو read null.
                "\u0698\u0628\u06c1",
                "language", "lang",
                "zuban", "zabaan"
            ) -> tokens.drop(1)
        // Round 51 Area C (F3): "medium urdu"
        // / "in urdu" name the language, but
        // medium/in are content words — the
        // prefix drops ONLY in the exact
        // two-token form, so a longer value
        // ("in urdu class", "medium english
        // notes") never canonicalises by a
        // stray preposition. This judge only
        // ever sees a language field/config
        // value, never body text.
        tokens.size == 2 &&
            tokens[0] in setOf("medium", "in") ->
            tokens.drop(1)
        else -> tokens
    }
    val base = effective.firstOrNull() ?: return null
    // Round 49 Area C: "Roman Urdu" /
    // رومن اردو is Urdu in Latin script — the
    // first token alone ("roman" / رومن) named
    // no language and dropped whole on config
    // and stored non-canonical on import.
    if (effective.size >= 2 &&
        ((effective[0] == "roman" &&
            effective[1] == "urdu") ||
            (effective[0] == "\u0631\u0648\u0645\u0646" &&
                effective[1] ==
                "\u0627\u0631\u062f\u0648"))
    ) {
        return "ur"
    }
    return when (base) {
        "ur", "urd", "urdu", "romanurdu",
        // Round 57 Area C (F6): urdhu.
        "urdhu",
        // Round 58 Area C (F11): urdoo.
        "urdoo",
        // Round 59 Area C (F11): urduu.
        "urduu",
        // Round 60 Area C (F11):
        // urduh / ordhu.
        "urduh", "ordhu",
        "\u0627\u0631\u062f\u0648",
        // Round 51 Area C (F3): Arabic names
        // — اللغة الأردية (folded الاردیہ),
        // bare أردية (اردیہ) and الأردو
        // (الاردو) read null while اللغة
        // العربية already read ar.
        "\u0627\u0644\u0627\u0631\u062f\u06cc\u06c1",
        "\u0627\u0631\u062f\u06cc\u06c1",
        "\u0627\u0644\u0627\u0631\u062f\u0648",
        // Round 52 Area C (F3): masculine
        // اللغة الأردي / bare أردي (folded
        // الاردی / اردی) beside the feminine.
        "\u0627\u0644\u0627\u0631\u062f\u06cc",
        "\u0627\u0631\u062f\u06cc" -> "ur"
        "en", "eng", "english",
        // Round 57 Area C (F6): inglish.
        "inglish",
        // Round 58 Area C (F11):
        // angraizi / angrezee / inglis.
        "angraizi", "angrezee", "inglis",
        // Round 59 Area C (F11):
        // angreeji.
        "angreeji",
        // Round 60 Area C (F11):
        // ingliss / englis.
        "ingliss", "englis",
        // Round 61 Area C (F11):
        // engliss.
        "engliss",
        // Round 49 Area C: angrezi spelling.
        "angrezi", "angreezi",
        "\u0627\u0646\u06af\u0631\u06cc\u0632\u06cc",
        // Round 51 Area C (F3): اللغة
        // الإنجليزية (folded الانجلیزیہ,
        // with ج) and bare إنجليزية.
        "\u0627\u0644\u0627\u0646\u062c\u0644\u06cc\u0632\u06cc\u06c1",
        "\u0627\u0646\u062c\u0644\u06cc\u0632\u06cc\u06c1",
        // Round 52 Area C (F3): masculine
        // اللغة الإنجليزي / bare إنجليزي
        // (folded الانجلیزی / انجلیزی).
        "\u0627\u0644\u0627\u0646\u062c\u0644\u06cc\u0632\u06cc",
        "\u0627\u0646\u062c\u0644\u06cc\u0632\u06cc" -> "en"
        "ar", "ara", "arabic",
        // Round 57 Area C (F6): arbi /
        // arabiya.
        "arbi", "arabiya",
        // Round 58 Area C (F11):
        // arabi / arbiya.
        "arabi", "arbiya",
        // Round 59 Area C (F11): arbic.
        "arbic",
        // Round 60 Area C (F11): arabbi.
        "arabbi",
        "\u0639\u0631\u0628\u06cc",
        // Round 49 Area C: العربية (folded
        // العربیہ), with or without a region
        // tail ("العربية (Arabic)").
        // Round 53 Area C (F3): bare عربية
        // (folded عربیہ) beside it, like
        // bare أردية / إنجليزية already did.
        "\u0627\u0644\u0639\u0631\u0628\u06cc\u06c1",
        "\u0639\u0631\u0628\u06cc\u06c1" -> "ar"
        // Round 51 Area C (F3): pashtu
        // spelling beside pashto/pushto.
        "ps", "pashto", "pushto", "pashtu",
        // Round 60 Area C (F11): pashtoo.
        "pashtoo",
        // Round 61 Area C (F11):
        // pakhtoo.
        "pakhtoo",
        // Round 62 Area C (F11):
        // pukhtoo.
        "pukhtoo",
        // Round 63 Area C (F11):
        // pukhtu / pakhtu / pushtoo.
        "pukhtu", "pakhtu",
        "pushtoo",
        // Round 64 Area C (F6):
        // pushtu.
        "pushtu",
        // Round 50 Area C (F5): pakhto/pukhto
        // spellings and پختو beside پشتو
        // (Urdu spelling) / پښتو (own script).
        "pakhto", "pukhto",
        "\u067e\u0634\u062a\u0648",
        "\u067e\u062e\u062a\u0648",
        // Round 49 Area C: پښتو, Pashto in its
        // own script (ښ, not ش).
        "\u067e\u069a\u062a\u0648" -> "ps"
        "fa", "farsi", "persian",
        "\u0641\u0627\u0631\u0633\u06cc",
        // Round 51 Area C (F3): Arabic
        // adjective الفارسية / فارسية,
        // like the en/ur/ar forms.
        "\u0627\u0644\u0641\u0627\u0631\u0633\u06cc\u06c1",
        "\u0641\u0627\u0631\u0633\u06cc\u06c1",
        // Round 52 Area C (F3): masculine
        // الفارسي, same class as en/ur above.
        "\u0627\u0644\u0641\u0627\u0631\u0633\u06cc" -> "fa"
        else -> null
    }
}

internal fun canonicalConfigLanguage(raw: String): String? =
    canonicalLanguageCode(raw)?.takeIf {
        it in setOf("ur", "en", "ar")
    }

/**
 * Absent/empty = defaults; a NON-EMPTY value
 * with no recognised language fails closed
 * (empty), never re-enables all three.
 * Round 57: a STRING value is parsed, not
 * dropped to defaults — "urdu" reads [ur]
 * and "ur,en" reads [ur, en] (the console
 * habit of typing the list as text silently
 * re-enabled all three before). The
 * supported_languages / supportedLanguages /
 * supported-languages / language keys read
 * too, first present wins like every other
 * key; a present-but-unrecognised value
 * fails closed and never falls through to
 * an alias behind it or to the defaults.
 */
internal fun parseConfigLanguages(
    data: Map<String, Any?>
): List<String> {
    var raw: Any? = null
    var present = false
    for (key in listOf(
        "languages",
        "supportedLanguages",
        "supported_languages",
        "supported-languages",
        "language",
        // Round 58 Area C (F11): langs /
        // locales / supportedLocales /
        // availableLanguages read too
        // (first present wins).
        "langs", "locales",
        "supportedLocales",
        "availableLanguages",
        // Round 59 Area C (F11):
        // supported_locales /
        // available_languages /
        // supported-locales /
        // languageCodes /
        // supported_langs read too.
        "supported_locales",
        "available_languages",
        "supported-locales",
        "languageCodes",
        "language_codes",
        "supported_langs",
        // Round 60 Area A F2: supportedLangs /
        // available_langs / enabledLanguages /
        // languageList read too (first present
        // wins, unrecognised fails closed).
        "supportedLangs", "available_langs",
        "enabledLanguages", "enabled_languages",
        "languageList", "language_list",
        // Round 60 Area C (F11):
        // languageOptions / localeCodes /
        // supported_language /
        // availableLocales read too
        // (twins too, first present
        // wins, unrecognised fails
        // closed).
        "languageOptions",
        "language_options",
        "language-options", "localeCodes",
        "locale_codes", "locale-codes",
        "supported_language",
        "supported-language",
        "availableLocales",
        "available_locales",
        "available-locales",
        // Round 61 Area A F7:
        // allowedLanguages /
        // activeLanguages / enabled_langs /
        // availableLangs read too (twins
        // too, first present wins,
        // unrecognised fails closed). The
        // bare "allowed" / "active" keys
        // stay OUT — a boolean active flag
        // elsewhere in the doc must not
        // fail the picker closed.
        "allowedLanguages",
        "allowed_languages",
        "allowed-languages",
        "activeLanguages",
        "active_languages",
        "active-languages",
        "enabled_langs", "enabled-langs",
        "availableLangs", "available-langs",
        // Round 61 Area C (F11):
        // permittedLanguages /
        // enabledLocales read too
        // (twins too, first present
        // wins, unrecognised fails
        // closed).
        "permittedLanguages",
        "permitted_languages",
        "permitted-languages",
        "enabledLocales",
        "enabled_locales",
        "enabled-locales",
        // Round 62 Area A F9:
        // visibleLanguages /
        // pickerLanguages / uiLanguages
        // read too (twins too, first
        // present wins, unrecognised
        // fails closed). Bare "visible" /
        // "ui" stay OUT, like bare
        // "allowed" / "active" above.
        "visibleLanguages",
        "visible_languages",
        "visible-languages",
        "pickerLanguages",
        "picker_languages",
        "picker-languages",
        "uiLanguages", "ui_languages",
        "ui-languages",
        // Round 62 Area C (F11):
        // allowedLocales /
        // permittedLocales read too
        // (twins too, first present
        // wins, unrecognised fails
        // closed).
        "allowedLocales",
        "allowed_locales",
        "allowed-locales",
        "permittedLocales",
        "permitted_locales",
        "permitted-locales",
        // Round 63 Area A F8:
        // displayLanguages /
        // interfaceLanguages /
        // appLanguages / selectedLanguages
        // / selectedLocales read too
        // (snake/kebab twins, plus the
        // kebab twins of the earlier
        // language keys), first present
        // wins, unrecognised fails closed.
        // Bare "display" / "app" /
        // "selected" stay OUT.
        "displayLanguages",
        "display_languages",
        "display-languages",
        "interfaceLanguages",
        "interface_languages",
        "interface-languages",
        "appLanguages", "app_languages",
        "app-languages", "selectedLanguages",
        "selected_languages",
        "selected-languages",
        "selectedLocales", "selected_locales",
        "selected-locales",
        "language-codes", "supported-langs",
        "available-languages",
        "enabled-languages", "language-list",
        "available-langs",
        // Round 63 Area C (F11):
        // activeLocales /
        // localeOptions read too
        // (twins too, first present
        // wins, unrecognised fails
        // closed).
        "activeLocales",
        "active_locales",
        "active-locales",
        "localeOptions",
        "locale_options",
        "locale-options",
        // Round 64 Area A F4: shown /
        // offered languages, language
        // choices, localeList and the
        // singular enabledLocale read
        // too (twins too, first present
        // wins, unrecognised fails
        // closed). Bare "shown" /
        // "offered" / "choices" stay
        // OUT, like bare "display".
        "shownLanguages",
        "shown_languages",
        "shown-languages",
        "offeredLanguages",
        "offered_languages",
        "offered-languages",
        "languageChoices",
        "language_choices",
        "language-choices", "localeList",
        "locale_list", "locale-list",
        "enabledLocale", "enabled_locale",
        "enabled-locale",
        // Round 64 Area C (F6):
        // displayLocales /
        // interfaceLocales /
        // appLocales / uiLocales /
        // visibleLocales /
        // pickerLocales read too
        // (twins too, first present
        // wins, unrecognised fails
        // closed).
        "displayLocales", "display_locales", "display-locales",
        "interfaceLocales", "interface_locales", "interface-locales",
        "appLocales", "app_locales", "app-locales",
        "uiLocales", "ui_locales", "ui-locales",
        "visibleLocales", "visible_locales", "visible-locales",
        "pickerLocales", "picker_locales", "picker-locales"
    )) {
        if (data.containsKey(key) && data[key] != null) {
            raw = data[key]
            present = true
            break
        }
    }
    if (!present) return listOf("ur", "en", "ar")
    // Round 59 Area A F3: ONE separator class
    // for the string form AND each list entry —
    // a joined list entry (["ur,en"]) read as
    // one entry whose first token was ur,
    // silently dropping en. Backslash, bullet,
    // middot, ~ = # @ * and ZWSP/ZWNJ join the
    // class. Hyphen stays OUT ("roman-urdu" is
    // one language); "English (US)" still reads
    // en (the region piece judges null).
    // Round 60 Area A F2: ^ $ % ! ? ' " ( )
    // [ ] { } < > ` and ZWJ / BOM /
    // soft-hyphen separate too — "ur^en"
    // read as one entry whose first token
    // was ur, silently dropping en.
    // "English (US)" still reads en (the
    // region piece judges null).
    // Round 61 Area A F7: dash/minus twins
    // (en/em dash, U+2212 minus, hyphen
    // variants — ASCII hyphen stays OUT for
    // roman-urdu / en-US), the remaining
    // Unicode spaces, fullwidth punctuation
    // twins, the katakana middle dot
    // (U+30FB / halfwidth U+FF65) and the
    // Urdu/Arabic separators (U+061F
    // question mark, U+06D4 full stop,
    // U+066A percent, U+066D star) separate
    // too — "ur–en" / "ur・en" / "ur۔en"
    // read as one entry and dropped en.
    val separator = Regex(
        "[,;|/\\\\\\s\\u060C\\u061B:+_&." +
            "\\u00A0\\u202F\\u3000" +
            "\\uFF0C\\uFF1B\\u3001" +
            "\\u2022\\u00B7~=#@*" +
            "\\u200B\\u200C" +
            "^\\$%!?'\"()\\[\\]{}<>`" +
            "\\u200D\\uFEFF\\u00AD" +
            "\\u2010\\u2011\\u2012\\u2013" +
            "\\u2014\\u2015\\u2212\\uFF0D" +
            "\\uFE58\\uFE63" +
            "\\u1680\\u2000\\u2001\\u2002" +
            "\\u2003\\u2004\\u2005\\u2006" +
            "\\u2007\\u2008\\u2009\\u200A" +
            "\\u205F" +
            "\\uFF1A\\uFF5C\\uFF0F\\uFF0B" +
            "\\uFF06\\uFF0E\\uFF3F\\uFF1D" +
            "\\uFF5E\\uFF03\\uFF20\\uFF0A" +
            "\\u30FB\\uFF65" +
            "\\u061F\\u06D4\\u066A\\u066D" +
            // Round 62 Area A F9: arrows,
            // multiply, guillemets, the
            // hyphenation point U+2027 and
            // fullwidth brackets separate
            // too — "ur\u2192en" / "ur\u00D7en" /
            // "ur\u00ABen\u00BB" / "ur\u2027en" /
            // "\uFF3Bur\uFF3D\uFF3Ben\uFF3D" read as
            // one entry and dropped en.
            "\\u2190-\\u2194\\u21D2" +
            "\\u00D7\\u2715\\u2716" +
            "\\u00AB\\u00BB\\u2039\\u203A" +
            "\\u2027" +
            "\\uFF08\\uFF09\\uFF3B\\uFF3D" +
            "\\uFF5B\\uFF5D\\uFF1C\\uFF1E" +
            // Round 63 Area A F8: fullwidth
            // ^ / ` / $ / \\ / small forms,
            // the remaining arrows, multiply
            // / divide / ratio / small-colon
            // twins and the presentation /
            // angle brackets separate too —
            // "ur\u22C5en" / "ur\u00F7en" /
            // "ur\u2236en" / "ur\uFE55en" read
            // as one entry and dropped en.
            "\\uFF3E\\uFF40\\uFF04\\uFF3C" +
            "\\uFF5F\\uFF60\\uFE5F\\uFE60" +
            "\\u21D0-\\u21D4\\u27F5-\\u27F7" +
            "\\u2B05\\u27A1\\u21A6\\u21AA" +
            "\\u21E6-\\u21E8\\u2934\\u2935" +
            "\\u22C5\\u2219\\u2A2F" +
            "\\u00F7\\u2215\\u2044\\u29F8" +
            "\\u2236\\u02F8\\uFE13\\uA789" +
            "\\u05C3\\uFE55" +
            "\\uFE59-\\uFE5E\\u3014-\\u301B" +
            "\\uFF62\\uFF63\\u27E6-\\u27EB" +
            "\\u2985\\u2986" +
            // Round 64 Area A F4: triangle
            // bullet / hyphen bullet /
            // Greek ano teleia / one-dot
            // leader / small full stop /
            // fullwidth apostrophe /
            // curly quotes / modifier
            // colon / broken bar / double
            // vertical line separate too.
            "\\u2023\\u2043\\u0387" +
            "\\u2024\\uFE52\\uFF07" +
            "\\u201C\\u201D\\u02D0" +
            "\\u00A6\\u2016" +
            // Round 64 Area C (F6):
            // line/paragraph separators,
            // ideographic full stop,
            // fullwidth ! ? %, and
            // ellipsis separate too.
            "\\u2028\\u2029\\u3002" +
            "\\uFF01\\uFF1F\\uFF05" +
            "\\u2026]+"
    )
    val entries: List<*> = when (raw) {
        is List<*> -> raw
        is String -> {
            // Bounded before any split copy: 20
            // entries of 64 chars plus separators
            // fit far inside this; a mega string
            // is malformed and fails closed.
            if (raw.length > MAX_CONFIG_LANGUAGES_RAW_CHARS) {
                return emptyList()
            }
            if (raw.isBlank()) {
                return listOf("ur", "en", "ar")
            }
            // Round 58 Area A F5: separators
            // widened — "ur،en" (Arabic comma),
            // "ur:en", "ur+en", NBSP-joined and
            // "ur_en" read as ONE entry whose
            // first token was ur, silently
            // dropping en. Arabic semicolon,
            // fullwidth comma/semicolon, the
            // ideographic comma and the other
            // Unicode spaces join the class.
            // Round 58 Area C (F11): & and .
            // separate too (ur&en / ur.en,
            // beside ur+en / ur:en above).
            raw.split(separator)
                .filter { it.isNotEmpty() }
        }
        // Present but neither list nor string
        // (a number / map / Boolean typo):
        // fail closed, never the defaults.
        else -> return emptyList()
    }
    // Round 49 Area A F3: the span cap was 16, but
    // the first-token alias judge (Round 48) made
    // full region names valid config values —
    // "English (United States)" (23) and
    // "Arabic (Saudi Arabia)" (21) were dropped by
    // the span judge before the alias judge ever
    // saw them, and as the sole entry left the
    // picker empty, while the import side (span
    // 512) accepted both. The cap is now
    // MAX_CONFIG_LANGUAGE_LENGTH (64): every real
    // language-plus-region name fits, a mega value
    // is still span-judged before any
    // trim/lowercase/split copy, and a sole
    // over-cap / unrecognised entry still fails
    // closed (empty), never re-enables all three.
    // Round 59 Area A F3: each entry is
    // span-judged at 64 FIRST (the Round 49
    // boundary — a sole over-cap entry still
    // fails closed, a mega entry is never
    // split whole), then split on the shared
    // separators so a joined entry reads
    // every language it names.
    val strings = entries.asSequence()
        .take(MAX_CONFIG_LANGUAGES)
        .mapNotNull { it as? String }
        .mapNotNull {
            boundedConfigSpanOrNull(
                it, MAX_CONFIG_LANGUAGE_LENGTH
            )
        }
        .flatMap { it.split(separator) }
        .filter { it.isNotEmpty() }
        .take(MAX_CONFIG_LANGUAGES)
        .toList()
    if (strings.isEmpty()) {
        return if (entries.isEmpty()) {
            listOf("ur", "en", "ar")
        } else emptyList()
    }
    return strings.mapNotNull {
        canonicalConfigLanguage(it)
    }.distinct()
}

// Round 12 Area C (owner-decision text): the website pill text
// is cloud-set; bound its display length so an over-long value
// cannot stretch the pill across the card. Blank/absent keeps
// the built-in default, exactly as before.
internal const val MAX_WEBSITE_BUTTON_TEXT_LENGTH = 40

/**
 * Round 13 Area C (P3-11): truncation must never split a
 * surrogate pair — a plain take() at an emoji boundary left a
 * lone high surrogate that renders as a broken glyph and can
 * poison JSON/Firestore writes downstream.
 */
internal fun String.truncateSurrogateSafe(maxLength: Int): String {
    if (maxLength <= 0) return ""
    if (length <= maxLength) return this
    var end = maxLength
    if (this[end - 1].isHighSurrogate()) end--
    return substring(0, end)
}

/**
 * Round 15 Area C (P3-5): a blocking connect/read must never
 * overshoot the caller's TOTAL deadline. The 15s-deadline
 * callers set connect 5s + read 8s once, but each phase resets
 * its own window — a read starting just before the deadline
 * blocked a full 8s past it (~23s total). Every blocking phase
 * now re-arms its timeout to min(cap, remaining). Never 0:
 * HttpURLConnection reads 0 as INFINITE. Callers check the
 * deadline before each phase and abort when it has passed, so
 * the 1ms floor only covers the check-to-block race.
 */
internal fun remainingTimeoutMillis(
    deadlineElapsedMillis: Long,
    nowElapsedMillis: Long,
    capMillis: Int
): Int {
    val remaining = deadlineElapsedMillis - nowElapsedMillis
    return minOf(capMillis.toLong(), remaining).coerceAtLeast(1L).toInt()
}

/**
 * Round 42 Area A F6: shared span judge for every
 * cloud string in this file (footer text/URL and
 * the Ask strings alike). trim() copied/scanned a
 * mega cloud value whole before the 40 / 2,048 /
 * instruction bound ever rejected it. The trimmed
 * span is judged without copying
 * (BackupCodec.boundedTrimmedSpan): a padded-but-
 * valid value keeps its span, a span past the cap
 * (or blank) reads absent and the caller takes its
 * default. Pure for tests.
 */
internal fun boundedConfigSpanOrNull(
    raw: String?,
    maxLength: Int
): String? = raw?.let {
    BackupCodec.boundedTrimmedSpan(it, maxLength)
}?.takeIf { it.isNotEmpty() }

// Round 51 Area A (P4): the pill text was the one
// cloud display string that bypassed the
// boundedConfigString strip — a bidi/format control
// in websiteButtonText rendered spoofed in the pill
// and reached TalkBack through its
// contentDescription, and a punctuation-only value
// ("...") left the clickable pill with an empty
// spoken name once HomeScreen trimmed the trailing
// dots. Route through the same strip as every
// other config string, re-trim padding the stripped
// controls had shielded from the span trim, and
// fall back to the default when nothing speakable
// (a letter or digit, any script) remains. Legit
// text — Urdu/Arabic script, a trailing period —
// is preserved exactly.
internal fun boundedWebsiteButtonText(raw: String?): String {
    // Round 52 Area A (P4): boundedConfigString
    // strips only the Cf/format class — ISO
    // controls and line separators (\n, \t, BEL,
    // NEL, U+2028) survived into this one-line
    // pill: visually truncated at maxLines=1,
    // spoken whole by TalkBack. Single-line
    // labels go through singleLineDisplayText
    // (control -> space, runs collapsed, trimmed);
    // multiline config text (emptyState,
    // instructions) is untouched.
    val cleaned = com.example.announcements
        .singleLineDisplayText(
            boundedConfigString(
                raw, DEFAULT_WEBSITE_BUTTON_TEXT,
                MAX_WEBSITE_BUTTON_TEXT_LENGTH
            )
        )
    return if (containsSpeakableLetterOrDigit(cleaned)) {
        cleaned
    } else {
        DEFAULT_WEBSITE_BUTTON_TEXT
    }
}

// Round 52 Area A (P4): shareLabel is the same
// one-line pill class as websiteButtonText and
// took the same ISO-control/newline bypass
// ("Share\nNow" truncated on screen, spoken
// whole), with no speakable fallback at all — a
// controls/punctuation-only value left the Share
// pill with an empty spoken name. Same route as
// the website pill: bounded + Cf strip,
// single-line, default when nothing speakable
// (a letter or digit, any script) remains.
internal fun boundedShareLabel(raw: String?): String {
    val cleaned = com.example.announcements
        .singleLineDisplayText(
            boundedConfigString(
                raw, DEFAULT_SHARE_LABEL,
                MAX_CONFIG_LABEL_LENGTH
            )
        )
    return if (containsSpeakableLetterOrDigit(cleaned)) {
        cleaned
    } else {
        DEFAULT_SHARE_LABEL
    }
}

internal fun containsSpeakableLetterOrDigit(
    text: String
): Boolean {
    var i = 0
    while (i < text.length) {
        val cp = Character.codePointAt(text, i)
        // Round 60 Area A F7: tatweel
        // (U+0640, a letter by class) alone
        // is not speakable — a tatweel-only
        // pill label shadowed the default.
        if (cp != 0x0640 &&
            Character.isLetterOrDigit(cp)
        ) {
            return true
        }
        i += Character.charCount(cp)
    }
    return false
}

// Round 13 Area C (P3-2): every cloud string is bounded — a
// hostile/accidental mega-value in qa_config must not be held
// in memory, sent to Gemini, or rendered whole. Instructions
// keep generous room (owner-edited prompts); display strings
// and the URL are tight. An over-long URL is dropped to the
// default, never truncated into a different link.
internal const val MAX_CONFIG_INSTRUCTION_LENGTH = 8_000
internal const val MAX_CONFIG_DISPLAY_LENGTH = 500
internal const val MAX_CONFIG_LABEL_LENGTH = 100
internal const val MAX_CONFIG_URL_LENGTH = 2_048
internal const val MAX_CONFIG_LANGUAGES = 20
// Round 57: raw-length cap for a languages
// STRING ("ur,en,...") before it is split —
// 20 entries at the 64-char span cap plus
// separators fit well inside 2,048.
internal const val MAX_CONFIG_LANGUAGES_RAW_CHARS = 2_048
// Round 49 Area A F3: 16 -> 64 (see
// parseConfigLanguages) — full region names
// like "English (United States)" are 23 chars.
internal const val MAX_CONFIG_LANGUAGE_LENGTH = 64

internal fun boundedConfigString(raw: String?, default: String, maxLength: Int): String =
    // Round 31 Area C (P4): trim at parse, like the
    // website text/URL beside it — a padded cloud
    // instruction/label rendered/sent with its padding.
    // Round 42 Area A F6: span-judged (see
    // boundedConfigSpanOrNull) — padded-valid kept,
    // mega span takes the default, never a mega trim.
    boundedConfigSpanOrNull(raw, maxLength)
        // Round 42 Area C (F22): labels/instructions
        // carry no bidi/format spoof controls.
        ?.let {
            com.example.announcements
                .stripUrlFormatControls(it)
        }?.takeIf { it.isNotBlank() } ?: default

internal fun boundedConfigUrl(raw: String?, default: String): String =
    // F6: span-judged before the 2,048 reject; an
    // over-long URL still drops to the default,
    // never truncated into a different link.
    boundedConfigSpanOrNull(raw, MAX_CONFIG_URL_LENGTH)
        ?: default

/**
 * Round 56 Area C (F15): snake_case aliases
 * for EVERY qa_config key — a doc written
 * ai_book_instruction / empty_state_text /
 * website_url (the Firestore console habit)
 * read defaults whole while ai_enabled
 * alone was honoured. Canonical first
 * present wins, like parseAiEnabled; a
 * present-but-malformed canonical still
 * takes its default, never the alias
 * behind it (the owner wrote that key).
 * Round 57: kebab twins for every key and
 * the languages string / supported_* /
 * language keys join the same rule
 * (parseConfigLanguages).
 */
internal fun parseQaConfigData(
    data: Map<String, Any?>
): QaConfig {
    fun stringValue(
        canonical: String,
        snake: String
    ): String? {
        // Round 57: the kebab twin of every key
        // too (ai-book-instruction /
        // empty-state-text / website-url — the
        // other console habit), derived from the
        // snake form so no key can miss its twin.
        val kebab = snake.replace('_', '-')
        for (key in listOf(canonical, snake, kebab)) {
            if (data.containsKey(key) &&
                data[key] != null
            ) {
                return data[key] as? String
            }
        }
        return null
    }
    return QaConfig(
        aiEnabled = parseAiEnabled(data),
        aiBookInstruction = boundedConfigString(
            stringValue(
                "aiBookInstruction",
                "ai_book_instruction"
            ),
            DEFAULT_AI_BOOK_INSTRUCTION,
            MAX_CONFIG_INSTRUCTION_LENGTH
        ),
        aiBookRerankInstruction =
            boundedConfigString(
                stringValue(
                    "aiBookRerankInstruction",
                    "ai_book_rerank_instruction"
                ),
                DEFAULT_AI_BOOK_RERANK_INSTRUCTION,
                MAX_CONFIG_INSTRUCTION_LENGTH
            ),
        aiTopicInstruction = boundedConfigString(
            stringValue(
                "aiTopicInstruction",
                "ai_topic_instruction"
            ),
            DEFAULT_AI_TOPIC_INSTRUCTION,
            MAX_CONFIG_INSTRUCTION_LENGTH
        ),
        aiAskFindInstruction =
            boundedConfigString(
                stringValue(
                    "aiAskFindInstruction",
                    "ai_ask_find_instruction"
                ),
                DEFAULT_AI_ASK_FIND_INSTRUCTION,
                MAX_CONFIG_INSTRUCTION_LENGTH
            ),
        aiBookTopicInstruction =
            boundedConfigString(
                stringValue(
                    "aiBookTopicInstruction",
                    "ai_book_topic_instruction"
                ),
                DEFAULT_AI_BOOK_TOPIC_INSTRUCTION,
                MAX_CONFIG_INSTRUCTION_LENGTH
            ),
        emptyStateText = boundedConfigString(
            stringValue(
                "emptyStateText", "empty_state_text"
            ),
            DEFAULT_EMPTY_STATE_TEXT,
            MAX_CONFIG_DISPLAY_LENGTH
        ),
        shareLabel = boundedShareLabel(
            stringValue("shareLabel", "share_label")
        ),
        languages = parseConfigLanguages(data),
        websiteButtonText =
            boundedWebsiteButtonText(
                stringValue(
                    "websiteButtonText",
                    "website_button_text"
                )
            ),
        websiteUrl = boundedConfigUrl(
            stringValue("websiteUrl", "website_url"),
            DEFAULT_WEBSITE_URL
        )
    )
}

object QaConfigStore {
    private const val CONFIG_DOC_ID = "main"
    private const val CACHE_TTL_MILLIS = 60L * 60L * 1000L // 1 hour
    // Round 13 Area C (P2-1): the fetch had NO timeout — a hung
    // Firestore read hung every Ask/Book search behind it.
    private const val FETCH_TIMEOUT_MILLIS = 10_000L

    @Volatile
    private var cached: QaConfig? = null

    @Volatile
    private var cachedAtMillis: Long = 0L

    // Round 13 Area C (P2-1): single-flight — concurrent fetches
    // (Ask + Book Finder opening together) each fired their own
    // cloud read and raced the cache write; a slow older load
    // could land after a newer one and re-stamp stale config as
    // fresh. One load at a time; waiters re-check the cache.
    private val fetchMutex = Mutex()

    // Generation of the cache slot, bumped on every accepted
    // write. A load writes back only if the slot is still the
    // generation it started from, so a superseded load can
    // never overwrite a newer cache entry.
    @Volatile
    private var cacheGeneration: Long = 0L

    /**
     * Reads qa_config/main (cached for an hour). Any failure — no doc,
     * no network, no permission — returns the built-in defaults, never
     * throws, so the app works exactly as before.
     */
    suspend fun fetch(context: Context): QaConfig {
        cached?.let {
            if (isCacheFresh(cachedAtMillis, System.currentTimeMillis(), CACHE_TTL_MILLIS)) {
                return it
            }
        }
        return fetchMutex.withLock {
            // Single-flight: a waiter whose twin just loaded
            // returns that load instead of reading again.
            cached?.let {
                if (isCacheFresh(cachedAtMillis, System.currentTimeMillis(), CACHE_TTL_MILLIS)) {
                    return@withLock it
                }
            }
            val generationAtStart = cacheGeneration
            val loaded = try {
                val firestore = FirebaseFirestore.getInstance(
                    context.applicationContext.getString(R.string.firestore_database_id)
                )
                // Round 13 Area C (P2-1): bounded wait — a timeout
                // is a failed fetch (AI-off, cache untouched,
                // next call retries), never a hung search.
                // Outer cancellation still propagates as
                // CancellationException, not a timeout null.
                val doc = withTimeoutOrNull(FETCH_TIMEOUT_MILLIS) {
                    firestore.collection("qa_config").document(CONFIG_DOC_ID).get().await()
                } ?: return@withLock QaConfig(aiEnabled = false)
                val data = doc.data
                if (data == null) {
                    QaConfig()
                } else {
                    // Round 56 Area C (F15): one
                    // parse, snake_case aliases
                    // for every key.
                    parseQaConfigData(data)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Round 6 Area C (P3): cancellation is not a failed
                // fetch — rethrow, never return the AI-off fallback
                // into a cancelled scope.
                throw e
            } catch (e: Exception) {
                // Fix 277 (B-NEW-19): a FAILED fetch is NOT cached and does
                // NOT fall back to aiEnabled=true. Before, the catch returned
                // QaConfig() (AI on) and cached it for an hour — a transient
                // failure both delayed owner config edits and silently
                // re-enabled AI rerank even when the owner had turned it off.
                // Now the failure returns AI-off and leaves the cache alone,
                // so the next fetch retries the cloud immediately.
                return@withLock QaConfig(aiEnabled = false)
            }
            // Round 13 Area C (P2-1): stamp AFTER the load, not
            // from before it — a slow load used to be born
            // already aged (or, with a backwards clock, stamped
            // in the future and "fresh" for over an hour). And
            // write only into the generation this load started
            // from, so a superseded load never clobbers a
            // newer entry.
            if (cacheGeneration == generationAtStart) {
                cached = loaded
                cachedAtMillis = System.currentTimeMillis()
                cacheGeneration++
            }
            loaded
        }
    }
}
