package com.example.qa

import android.content.Context
import com.example.R
import com.example.data.local.AppDatabase
import com.example.data.local.buildTokenQuery
import com.example.data.local.expandKeywordsNorm
import com.example.data.local.normalizeKeywords
import com.example.data.local.normalizeSearchToken
import com.example.data.local.normalizeUrduDigits
import com.example.data.local.splitGluedCalendarYearToken
import com.example.data.local.stripArabicDiacritics
import com.example.data.local.buildTokenQueryForCategory
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

// Fix 247 (Ask Any Question, 2 Dec 2026): cloud Q&A search.
// Fix 303 (local search, owner order 5 Dec 2026): knowledge lives on
// the PHONE now (Room local_qa), downloaded as versioned gzipped JSON
// from GitHub — Firestore's 50k/day free read quota is Durood-only,
// so search costs zero reads and works offline. Phase 1 matching is
// keyword based and runs on Room queries: same normalized-keyword
// scoring, same decisive gate, same rerank — only the fetch changed,
// never the ranking. The search NEVER invents an answer — it only
// returns stored entries. No match at all means the caller shows
// "Not available yet". (logUnanswered below is the one Firestore
// piece left — a write, only on a genuine miss.)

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
    // Fix 270 (3 Dec 2026): the full Arabic text of a Durood, stored on
    // the Durood's own entry (seeded live from "Durood Shareef ki
    // Barkatain") — the answer card's "View Durood-e-Taj" button opens
    // this text. linkedDuroodId points at the entry that holds the text;
    // linkedDuroodLabel is the button's exact label. Empty = no button.
    val duroodTextAr: String = "",
    val linkedDuroodId: String = "",
    val linkedDuroodLabel: String = "",
    // Fix 292 (owner 4 Dec 2026): the source book's download link —
    // the answer card's "Download Book" button opens it, so the user
    // can fetch the book the answer came from. keywordsNorm is the
    // vowel-stripped Latin form of keywords — Roman Urdu has no fixed
    // spelling ("chnda" vs "chanda"), so the query matches on the
    // normalized form instead of the exact spelling.
    val bookDownloadUrl: String = "",
    // Fix 293 (owner 4 Dec 2026): the exact DI reader page the answer
    // came from (bookslibrary/.../page-N) — the card's "Read this page"
    // link opens it, so the user can read on from the very page.
    // Blank until the backfill lands (after the Firestore daily read
    // quota resets); the card hides the link while blank.
    val bookPageUrl: String = "",
    val keywordsNorm: List<String> = emptyList(),
    val keywords: List<String> = emptyList(),
    val active: Boolean = true
)

data class QaSearchOutcome(
    val entries: List<QaEntry> = emptyList(),
    // Fix 282 (Round 13, R12-B-P2-3): true ONLY when the stored
    // Firestore read failed. False on the normal empty path (a read
    // that succeeded and found nothing). The caller uses it to show
    // "Could not search right now" instead of "Not available yet" and
    // to NOT log the question as unanswered on infra failure.
    // (Round 13 scope change, owner order 3 Dec 15:17 PKT — DI live
    // search OFF: there is no second live read any more, so the flag
    // is the stored read alone; the old "BOTH reads failed" form died
    // with the live fallback.)
    val searchFailed: Boolean = false,
    // Fix 288 (search speed, owner order 3 Dec 2026): false when the
    // keyword results are decisive (top score >= 2x the second, or top
    // matched >= 4) — the Gemini rerank is skipped entirely then — and
    // false when there is nothing worth reranking (< 2 entries). The
    // dialog background-reranks only while this is true.
    val rerankable: Boolean = true,
    // Fix 301 (AI search stage 2, owner 4 Dec 2026 — "keyword pehle, na
    // mile to AI dhoonde"): true whenever Stage 1 was NOT decisive
    // (and the stored read did not fail) — including when it found
    // nothing at all. The dialog runs the background AI find on it
    // (aiFindAnswers: second keyword pass with AI terms, then the
    // wider-pool rerank). False on a decisive result and on a failed
    // read (a second pass would fail the same way).
    val aiFindable: Boolean = false,
    // Fix 303 (local search): true when the starter file has not
    // landed yet (first seconds after install — it is bundled, so
    // this is only the import window) — the caller shows the
    // downloading line instead of "Not available yet" and does NOT
    // log the question as unanswered.
    val dataNotReady: Boolean = false,
    // Fix 303 (owner spec 15:06): true while File B (the books
    // catalog) is still downloading — the caller shows the
    // downloading line on ANY search, book or question, and does
    // NOT log the question as unanswered until the download is
    // complete.
    val downloading: Boolean = false
)

// Fix 293 (owner 4 Dec 2026): "More on this topic" — one row of the
// topic list: every question of a single book. Light on purpose —
// no answers ride along (the largest book is 230 questions); the full
// entry loads on tap through getEntryById(). Titles ride in all three
// languages so the rows follow the picked language like the card does.
// Round 25 Area C (P3): questionEn/questionAr ride too — the topic
// filter (topicRowHits) judged only question/questionUr/titles, so an
// Arabic or English query that found the open entry through its
// questionAr/questionEn (as the main scorer does) dropped sibling rows
// whose only hit was in those fields.
data class QaTopicRow(
    val id: String,
    val title: String,
    val titleEn: String = "",
    val titleAr: String = "",
    val question: String,
    val questionUr: String,
    val questionEn: String = "",
    val questionAr: String = ""
)

class QaRepository(private val context: Context, private val localDb: AppDatabase) {

    // Fix 303: the only data source for search is Room now. The
    // Firestore instance below serves ONE write — logUnanswered —
    // and nothing else in this file.
    private val qaDao get() = localDb.localQaDao()

    private val firestore: FirebaseFirestore = FirebaseFirestore.getInstance(
        context.applicationContext.getString(R.string.firestore_database_id)
    )

    // Fix 288: in-memory search cache — query -> outcome. Access-ordered
    // LRU: the eldest entry is evicted past 20 queries; entries older
    // than 10 minutes are treated as a miss. Failed reads are never
    // cached (a cached failure would keep showing "Could not search
    // right now"). The cached outcome is never mutated — rerank builds
    // a new list — so a repeat returns the same list object safely.
    private data class CachedSearch(val outcome: QaSearchOutcome, val atMillis: Long)

    private val searchCache = object : LinkedHashMap<String, CachedSearch>(
        SEARCH_CACHE_MAX_ENTRIES, 0.75f, true
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, CachedSearch>
        ): Boolean = size > SEARCH_CACHE_MAX_ENTRIES
    }

    private fun cacheKey(question: String): String =
        // Fix 303: the local-data version is part of the key — a fresh
        // file never serves a result cached from the old file.
        question.trim().lowercase().replace(Regex("\\s+"), " ") +
            "|v${LocalDataSync.currentDataVersion()}"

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
            // Round 31 Area C (P3-2): the remaining English
            // filler + Urdu/Roman filler. in/on/to/and
            // derived into stored keywordsNorm and passed
            // the two-signal floor on filler alone (the
            // stored side now filters them too — see
            // SEARCH_STOPWORDS in LocalSearchEntities).
            // "will" is auxiliary in every starter Q&A
            // (census x185); the one content use is a
            // BOOK ("madani will"), so BookRepository
            // deliberately keeps it.
            "in", "on", "for", "to", "and", "or", "with", "from", "by", "at",
            "this", "that", "you", "not", "will",
            "par", "per", "wala", "karna", "hota", "batao",
            "کیا", "ہے", "ہیں", "کا", "کی", "کے", "کو", "سے", "میں", "اور", "یا",
            "یہ", "وہ", "تو", "بھی", "نہیں", "مجھے", "میرا", "میری", "کچھ",
            "کون", "کونسا", "کیسا", "کتنا",
            "پر", "ہو", "لیے", "والا", "بعد", "کرنا",
            // Round 24 Area C (P2): Arabic question words —
            // "ما حكم الصلاة" must search on حكم/الصلاة alone,
            // not burn tokens (and AND-fetch slots) on ما.
            "ما", "في", "من", "على", "هل", "كيف"
        // Round 24 Area C (P2): judged in folded form, like
        // every token reaching the check (في -> فی, على ->
        // علی, كيف -> کیف under the shared variant fold).
        ).map { stripArabicDiacritics(it) }.toSet()

        // Fix 312: number words are numbers — the map and the
        // token skeleton live in LocalSearchEntities
        // (SEARCH_NUMBER_WORDS / normalizeSearchToken, Round 17
        // Area C) so query and stored sides share one form.

        // Round 19 Area C (P3-2): generic name/title tokens.
        // Every Durood entry carries durood/fazilat/salat in
        // its keywords by construction (name derivation), so
        // a one-word "durood" / "fazilat" query matched all
        // 136 entries through the single-match floor and
        // flooded the results. These tokens carry no
        // discriminating signal and never count toward the
        // floor (a distinctive fazilat word — khwab / shifa /
        // rizq — still does).
        // Round 20 Area C (P3-1): genericity is judged on the
        // RAW token, pre-skeleton. Judged on the skeleton,
        // real words colliding with a generic skeleton were
        // treated as generic themselves — islam / aslam /
        // salim (slm, like salam), dard (drd, like durood)
        // and fazal (fzl, like fazail) all scored zero, so
        // "islam kya hai" answered "Not available yet". The
        // raw set below is the genericity judge; the
        // skeleton set only marks which skeletons need the
        // raw check (see scoreQaEntries).
        // Round 29 Area C (P3): durud (and its darud/dorud
        // spellings) skeletonize to the same drd but were
        // missing here, so the non-generic-collision
        // exception counted the raw keyword "durud" — carried
        // by most Durood entries — as distinctive signal and
        // a one-word "durud" query flooded through the
        // single-keyword floor exactly as "durood" did before
        // Round 19. dard stays out: a real word, not generic.
        // Round 30 Area C (P3): same hole, other spellings —
        // drood/paak/fazaail skeletonize onto drd/pk/fzl but
        // were missing raw, so "drood khwab" scored the
        // generic word as distinctive signal (matched 2 vs
        // durood's 1) and a one-word drood could pass the
        // floor; صلوات (x2 keywords) was outside the set
        // while صلوٰة/صلوۃ/صلاۃ were in. All four join;
        // the set folds each entry, so صلوات is stored in
        // its folded form like its sisters.
        // Round 34 Area C (F4): fazilaat/durod were the
        // same hole again — skeletons fzlt/drd already
        // generic, raw forms missing, so the exact-title
        // floor refused "durood fazilaat" against
        // "Durood Pak ki fazilat" (genericity mismatch
        // on fzlt). fazeelat was already in.
        // Round 37 Area C (F9): duroode/daroode (the
        // izafat spelling, "duroode pak") were the same
        // hole yet again — skeleton drd generic, raw
        // form missing, exact-title floor refused.
        // Judged by ROOT + trailing -e below
        // (isGenericRawToken) instead of listing every
        // spelling: duroode/daroode/dorode/fazilate/
        // shareefe all land on their generic root,
        // while dard (no generic root) stays real.
        private val GENERIC_MATCH_RAW_TOKENS = listOf(
            "durood", "darood", "dorood", "durud", "darud",
            "dorud", "drood", "durod", "fazilat", "fazeelat",
            "fazilaat",
            "fazail", "fazaail", "sharif", "shareef", "pak",
            "paak", "salat",
            "salaat", "salawat", "salam", "salaam", "virtue",
            "blessing", "blessings",
            "درود", "فضیلت", "فضائل", "شریف", "پاک",
            "صلوٰة", "صلوۃ", "صلاۃ", "صلوات", "سلام",
            // Round 42 Area C (F19): definite-article
            // and izafat generic forms.
            "الصلاة", "الصلوة", "السلام",
            "duroodi", "shareefi"
        ).map { stripArabicDiacritics(it.lowercase()) }.toSet()
        private val GENERIC_MATCH_TOKENS =
            GENERIC_MATCH_RAW_TOKENS
                .map { normalizeSearchToken(it) }.toSet()

        // Round 37 Area C (F9): see above. [raw] is a
        // folded raw token (lowercase + diacritic fold,
        // as every caller passes).
        internal fun isGenericRawToken(raw: String): Boolean =
            raw in GENERIC_MATCH_RAW_TOKENS ||
                (raw.length > 1 && raw.endsWith('e') &&
                    raw.dropLast(1) in GENERIC_MATCH_RAW_TOKENS)

        // Round 42 Area C (F19): exact titles past
        // 10 content tokens truncated mid-title.
        private const val MAX_QUERY_TOKENS = 16
        // Fix 277 (B-NEW-11): raised from 10 to 30 — the old unordered
        // first-10 could miss the best match entirely (an 11th entry
        // with more keyword hits never reached the scorer). Scoring
        // still ranks by matched keywords, best first; 30 docs is one
        // small read, no composite index needed.
        private const val MAX_RESULTS = 30
        // Fix 288: in-memory search cache — last 20 queries, 10-min TTL.
        private const val SEARCH_CACHE_MAX_ENTRIES = 20
        private const val SEARCH_CACHE_TTL_MILLIS = 10 * 60 * 1000L

        // Round 31 Area C (P1 compile blocker): these members
        // lived in a SECOND companion-object at the end of
        // the class (Round 10) — Kotlin allows only one
        // companion per class, so the file did not compile.
        // Merged here; behaviour unchanged.
        // Round 10 Area C: the log id was millisecond-only, so
        // two misses in the same millisecond (or two phones)
        // collided on one doc and one log silently overwrote
        // the other. The UUID suffix makes every log its own
        // doc; the shape still passes the rules' isValidId
        // (letters/digits/underscore/hyphen, well under 128).
        internal fun unansweredLogId(
            nowMillis: Long,
            unique: String = java.util.UUID.randomUUID().toString()
        ): String = "qa_${nowMillis}_$unique"

        internal fun normalizedUnansweredType(type: String): String =
            if (type == "book") "book" else "question"

        // Round 11 Area C (P2-1): cap for the unanswered-log write.
        internal const val UNANSWERED_LOG_TIMEOUT_MILLIS = 10_000L
    }

    // Round 20 Area C (P3-1): the raw (pre-skeleton) query
    // tokens — tokenize() below is this list skeletonized.
    // The scorer needs the raw forms to judge genericity
    // (islam vs salam, both slm), so both ride the one
    // pipeline and can never drift.
    private fun rawTokenList(question: String): List<String> =
        // Round 19 Area C (P3-4): strip airaab BEFORE the
        // split — the marks are Mn and shatter a vocalised
        // word (دُرُود) into single letters the length
        // floor then drops.
        stripArabicDiacritics(normalizeUrduDigits(question.lowercase()))
            .split(Regex("[^\\p{L}\\p{N}]+"))
            // Round 20 Area C (P3-4): a glued Urdu year
            // (پیپر2023) splits at the digit boundary, the
            // BookRepository rule — the stored side now
            // carries the parts (keywordsToText / normSingles),
            // so the query must ask in parts too.
            .flatMap { splitGluedCalendarYearToken(it) }
            // Fix 312: a lone digit IS a token ("5" in "5 Nehry") —
            // the old length>=2 rule dropped every numeral, so the
            // rivers question never got credit for its "paanch".
            // Round 14 Area C (P2-1): isNotEmpty first — the empty
            // split piece (leading/trailing punctuation) passes
            // all{isDigit} vacuously, so "" became a query token,
            // burned one of the 10 token slots and matched the
            // empty keyword in the fetch. A single digit stays.
            .filter {
                it.isNotEmpty() &&
                    (it.length >= 2 || it.all { c -> c.isDigit() }) &&
                    it !in STOPWORDS
            }

    internal fun tokenize(question: String): List<String> =
        rawTokenList(question)
            // Round 16 Area C (P3-2): normalize BEFORE the cap.
            // Distinct-then-take on the raw forms let synonyms
            // ("paanch" + "five" + "۵", all -> "5") burn three
            // of the 10 slots, dropping a real 11th word; the
            // distinct that matters is the normalized one.
            .map { normalizeToken(it) }
            .distinct()
            .take(MAX_QUERY_TOKENS)

    // Round 20 Area C (P3-1): the raw forms behind the
    // skeleton tokens tokenize() kept (cap included) — a
    // raw form whose skeleton fell past the cap judges
    // nothing. Every kept raw form rides along, so a query
    // carrying both "salam" and "islam" (one slm skeleton)
    // still shows the scorer its non-generic raw word.
    internal fun rawQueryTokens(question: String): List<String> {
        val skeletons = tokenize(question).toSet()
        return rawTokenList(question)
            .filter { normalizeToken(it) in skeletons }
            .distinct()
    }

    // Fix 292 (owner 4 Dec 2026): Roman Urdu has no fixed spelling —
    // "chnda" vs "chanda", "dorood" vs "durood", "jaiz" vs "jayez".
    // A Latin token is normalized by stripping vowels (and a trailing
    // 'y'), so the query and the stored keywordsNorm meet on one form.
    // Non-Latin tokens (Urdu script) pass through unchanged. The
    // original is kept when the stripped form would be under 2 chars.
    internal fun normalizeToken(token: String): String =
        // Round 17 Area C (P3): shared skeleton (digit folding,
        // number words, vowel strip) — see normalizeSearchToken.
        normalizeSearchToken(token)

    // Fix 293: one mapping from a stored row to QaEntry — shared by
    // searchKeywordUncached(), getById(), getEntryById() and
    // getQuestionsByBook(), so the field list is written once and new
    // fields (bookDownloadUrl, bookPageUrl, keywordsNorm) reach every
    // reader. Fix 303: the mapping now lives on the Room entity
    // (LocalQaEntity.toQaEntry()) — same fields, same values.
    // Fix 303: the keyword fetch + score, split out so Stage 2a can
    // run a SECOND pass with AI-understood terms through the exact
    // same scorer — the pass is decisive by the same gate (Fix 296).
    internal fun scoreQaEntries(
        entries: List<QaEntry>,
        tokens: List<String>,
        // Round 20 Area C (P3-1): the raw query forms behind
        // [tokens] (rawQueryTokens). Empty only for a direct
        // skeleton-only caller, which keeps the old
        // skeleton-generic judgement — production always
        // passes the raw forms.
        rawTokens: List<String> = emptyList()
    ): List<Pair<QaEntry, Int>> {
        // Round 20 Area C (P3-1): skeletons whose raw query
        // form is a REAL word, not a generic one (islam ->
        // slm, dard -> drd, fazal -> fzl). Such a skeleton
        // counts as signal only for an entry whose own raw
        // words carry a non-generic word on that skeleton —
        // the islam entry answers "islam", while every
        // Durood entry (raw durood/salam/fazail only) still
        // scores zero for it and never floods. A generic
        // raw form (salam / durood / fazail itself) counts
        // for nobody, exactly as Round 19.
        val nonGenericRawSkeletons = rawTokens
            .map { stripArabicDiacritics(it.lowercase()) }
            .filter { !isGenericRawToken(it) }
            .map { normalizeToken(it) }
            .toSet()
        fun signalCounts(
            skeleton: String,
            storedRawWords: Set<String>
        ): Boolean {
            if (skeleton !in GENERIC_MATCH_TOKENS) return true
            if (skeleton !in nonGenericRawSkeletons) return false
            return storedRawWords.any { raw ->
                !isGenericRawToken(raw) &&
                    normalizeToken(raw) == skeleton
            }
        }
        return entries.mapNotNull { entry ->
            if (!entry.active || entry.question.isEmpty() || entry.answer.isEmpty()) {
                return@mapNotNull null
            }
            // Fix 292: score on the normalized keywords — the query
            // tokens are normalized in tokenize(), so "chnda" meets the
            // stored "chanda" as "chnd". Entries seeded before
            // keywordsNorm existed fall back to normalizing their
            // keywords here, so nothing silently scores zero.
            // Round 14 Area C (P2-2): trim/lowercase/distinct on
            // read — a stored " Hidayah " / duplicate keyword
            // never matched the lowercase token (or counted
            // twice) for rows imported before import
            // normalization landed.
            // Round 18 Area C (P3-4): phrase keywordsNorm
            // entries expand to singles — a phrase never
            // equals one query token.
            val normKeywords = expandKeywordsNorm(entry.keywordsNorm).ifEmpty {
                normalizeKeywords(entry.keywords)
                    .flatMap { it.split(Regex("[^\\p{L}\\p{N}]+")) }
                    // Round 20 Area C (P3-4): glued Urdu-year
                    // parts, like normSingles.
                    .flatMap { splitGluedCalendarYearToken(it) }
                    .filter { it.isNotEmpty() }
                    .map { normalizeToken(it) }.distinct()
            }.ifEmpty {
                // Round 17 Area C (P3): no keywordsNorm AND no
                // keywords — fall back to the title/question
                // words so the entry can still score.
                // Round 24 Area C (P2): every language's
                // title/question feeds the fallback — the
                // Arabic pair (and questionUr) were missing,
                // so a keyword-less Arabic entry scored zero
                // for its own Arabic question.
                storedScorerWords(
                    entry.title + " " + entry.question + " " +
                        entry.titleEn + " " + entry.questionEn + " " +
                        entry.questionUr + " " + entry.titleAr + " " +
                        entry.questionAr
                ).toList()
            }
            val matchedTokens = normKeywords.filter { it in tokens }
            if (matchedTokens.isEmpty()) return@mapNotNull null
            // Round 20 Area C (P3-1): the entry's raw words,
            // for the generic-collision check above — its
            // question/title words, its keyword words, and
            // (a Durood's answer IS its fazilat text, the
            // same source the keywordsNorm derivation uses)
            // its answer words. keywordsNorm itself is NOT a
            // raw source: a stored skeleton ("drd") is not a
            // real word and must not vouch for "dard".
            val qRawWords = storedRawWords(
                entry.question + " " + entry.questionUr + " " +
                    entry.questionEn + " " + entry.questionAr + " " +
                    entry.title + " " + entry.titleEn + " " + entry.titleAr
            )
            val keywordRawWords =
                storedRawWords(entry.keywords.joinToString(" "))
            val allRawWords = qRawWords +
                keywordRawWords +
                // Round 35 Area C (F1): trim like the DAO's
                // LOWER(TRIM()) — a preserved " Durood " row
                // was invisible here, so its answer words
                // never vouched / derived.
                if (entry.category.trim().equals(
                        LocalDataSync.DUROOD_CATEGORY, ignoreCase = true
                    )
                ) {
                    storedRawWords(entry.answer)
                } else {
                    emptySet()
                }
            // Round 19 Area C (P3-2): generic tokens do not
            // inflate the matched count either — it feeds the
            // decisive gate (matched >= 4 / 2x) and the sort.
            // Round 20 Area C (P3-1): genericity judged raw
            // (signalCounts) — a non-generic collision word
            // the entry itself carries counts normally.
            val matched = matchedTokens.count {
                signalCounts(it, allRawWords)
            }
            // Fix 306 (exact answer first, owner 5 Dec 2026): the
            // keyword count alone puts a SPECIFIC question on top of
            // the GENERAL one it was asked about ("Jumma ke din
            // Durood ki kasrat ki fazilat" over "Durood Pak parhne
            // ki fazilat") — both match the same keywords, and the
            // file order breaks the tie. Three more signals, all
            // from the entry itself:
            // - bookHits: the query's words in the entry's BOOK name
            //   ("durood sharif" asked -> the Durood book's entries
            //   first, not a Muzakra entry that merely mentions it).
            // - qHits: the query's words in the entry's question /
            //   title, in every script the entry carries (question +
            //   questionUr + questionEn + questionAr + title +
            //   titleEn + titleAr) — the exact question asked.
            // - coverage: qHits over the question's content words —
            //   the general question is mostly the query, the
            //   specific one carries extra specifics (Roz-e-Jumma,
            //   80 baar). Only a tie-breaker after qHits, so a short
            //   question matching one word never beats the exact one
            //   matching two.
            val qWords = storedScorerWords(
                entry.question + " " + entry.questionUr + " " +
                    entry.questionEn + " " + entry.questionAr + " " +
                    entry.title + " " + entry.titleEn + " " + entry.titleAr
            )
            val qHits = tokens.count { it in qWords }
            val coverage = if (qWords.isEmpty()) 0.0 else qHits.toDouble() / qWords.size
            val bWords = storedScorerWords(entry.bookName)
            val bHits = tokens.count { it in bWords }
            // Round 19 Area C (P3-2): keyword and title
            // signals are separate. keywordsNorm merges
            // derived title/question words (Round 18), so a
            // title word counted as a "keyword" hit and two
            // shared title words passed the keyword floor
            // even when the entry's real keywords matched
            // nothing. keywordSignal counts matched tokens
            // that are neither generic nor title/question
            // words (real keywords + a Durood's fazilat
            // derivation); qSignalHits is the title/question
            // signal with generic tokens removed.
            val keywordSignal = matchedTokens.count {
                signalCounts(it, allRawWords) && it !in qWords
            }
            val qSignalHits = tokens.count {
                it in qWords && signalCounts(it, qRawWords)
            }
            // Round 32 Area C (P3-2): the exact-title
            // phrase the Round 19 comment promised. A
            // title/question field whose content words are
            // ONLY the query tokens plus generic words
            // ("Durood Pak ki fazilat" for "durood
            // fazilat", "Quran Pak" for "quran pak") is
            // the general entry the user named. A field
            // carrying a distinctive extra word ("Durood
            // e Taj ki fazilat", "Quran Pak ki tilawat")
            // is a specific entry a generic query must
            // not flood in.
            // Round 33 Area C (P3-1): judged RAW per field,
            // like signalCounts — the skeleton compare let
            // a generic-collision word vouch for the
            // phrase ("dard fazilat" passed "Durood Pak ki
            // fazilat" on drd+fzl with pk generic, the
            // reverse "durood fazilat" passed a "Dard ki
            // fazilat" field, "salam pak" passed "Islam
            // Pak" on slm). Every query token must be
            // vouched by a field raw word of the SAME
            // genericity (generic query word <- generic
            // field word, distinctive <- distinctive;
            // spelling variants dorood/durood and
            // khwaab/khwab still meet), and every field
            // raw word must be generic-raw or a vouched
            // distinctive query word — a distinctive
            // extra hiding on a generic skeleton (islam
            // beside durood/fazilat) refuses the phrase.
            val rawQueryBySkeleton = rawTokens
                .map { stripArabicDiacritics(it.lowercase()) }
                .groupBy { normalizeToken(it) }
            val exactTitlePhrase = tokens.size >= 2 &&
                listOf(
                    entry.title, entry.titleEn, entry.titleAr,
                    entry.question, entry.questionUr,
                    entry.questionEn, entry.questionAr
                ).any { field ->
                    val rawWords = storedRawWords(field)
                    val words = rawWords
                        .map { normalizeToken(it) }.toSet()
                    rawWords.isNotEmpty() &&
                        tokens.all { token ->
                            token in words &&
                                (rawQueryBySkeleton[token]?.let { queryRaws ->
                                    rawWords.any { raw ->
                                        normalizeToken(raw) == token &&
                                            queryRaws.any { queryRaw ->
                                                isGenericRawToken(queryRaw) ==
                                                    isGenericRawToken(raw)
                                            }
                                    }
                                } ?: true)
                        } &&
                        rawWords.all { raw ->
                            isGenericRawToken(raw) ||
                                (normalizeToken(raw) in tokens &&
                                    rawQueryBySkeleton[normalizeToken(raw)]
                                        ?.any {
                                            !isGenericRawToken(it)
                                        } != false)
                        }
                }
            // Cluster C (R20): exact raw-word
            // hits break skeleton ties. islam /
            // aslam / salim all skeletonise to
            // slm, so qHits tied at 1 and
            // coverage put the short "Islam
            // kya hai" first for an "aslam"
            // query. The entry carrying the
            // query's own raw word (question /
            // title / keywords, never a
            // Durood answer's fazilat text)
            // is the one asked for. After
            // qHits, before coverage: a
            // spelling variant still meets on
            // skeleton qHits exactly as
            // before, exact spelling only
            // breaks the tie.
            val rawHits = rawTokens
                .map {
                    stripArabicDiacritics(it.lowercase())
                }
                .distinct()
                .count {
                    it in qRawWords ||
                        it in keywordRawWords
                }
            Quad(
                entry, matched, qHits, bHits, coverage,
                rawHits = rawHits,
                keywordSignal = keywordSignal,
                qSignalHits = qSignalHits,
                exactTitlePhrase = exactTitlePhrase,
                // Round 35 Area C (F1): trimmed compare —
                // see the allRawWords site above; a padded
                // row dropped by the single-fazilat floor.
                isDurood = entry.category.trim().equals(
                    LocalDataSync.DUROOD_CATEGORY, ignoreCase = true
                )
            )
            // Fix 312 (owner 6 Dec 2026 — "wazu ka tareeqa" showed
            // "shukr ke tareeqe", "ghusl ka tareeqa" the same): a
            // single shared generic token ("tareeqa" -> "trq") is NOT
            // an answer. An entry only reaches the results when its
            // own question shares at least two words with the question
            // asked (one, for a one-word query) — or when two of its
            // keywords hit. Below that floor the result is empty and
            // the dialog shows "Not available yet", exactly as the
            // owner ordered for the no-answer queries. The floor lives
            // in the shared scorer, so the Stage 2a second pass gets
            // it too; the Fix 296 gate below still only decides the
            // rerank / AI-find.
        }.filter { quad ->
            // Round 18 Area C (P3-3): a Durood entry whose
            // single fazilat keyword hits (khwab / shifa /
            // rizq) is a real answer — its name/title does
            // not carry the fazilat word, so qHits stays 0
            // and the old floor dropped it. Ordinary Q&A
            // keeps the two-signal floor (no flooding).
            // Round 19 Area C (P3-2): the floor judges the
            // separated signals, generic tokens excluded —
            // "durood" / "fazilat" alone (or together, unless
            // the title is exactly that phrase) no longer
            // floods every Durood entry, while one distinctive
            // fazilat keyword still returns its entry.
            // Round 32 Area C (P3-2): the all-tokens-in-
            // title clause bypassed that promise — it had
            // no exact-title or coverage condition, so
            // "durood fazilat" passed every entry whose
            // question/title merely contained both generic
            // words and "quran pak" passed all 37 such
            // entries. The clause now IS the exact-title
            // phrase check above; a generic-only (or one-
            // distinctive-plus-generic) query reaches only
            // the general entry it names, never the flood.
            quad.qSignalHits >= minOf(2, tokens.size) ||
                quad.exactTitlePhrase ||
                quad.qSignalHits + quad.keywordSignal >= 2 ||
                (quad.isDurood && quad.keywordSignal >= 1)
        }.sortedWith(
            compareByDescending<Quad> { it.bHits }
                .thenByDescending { it.qHits }
                .thenByDescending { it.rawHits }
                .thenByDescending { it.coverage }
                .thenByDescending { it.matched }
        ).map { it.entry to it.matched }
    }

    // Fix 306: the four sort keys of scoreQaEntries, kept together so
    // the pair the callers use (entry + matched) stays unchanged.
    private data class Quad(
        val entry: QaEntry,
        val matched: Int,
        val qHits: Int,
        val bHits: Int,
        val coverage: Double,
        val rawHits: Int = 0,
        val keywordSignal: Int = 0,
        val qSignalHits: Int = 0,
        val exactTitlePhrase: Boolean = false,
        val isDurood: Boolean = false
    )

    /**
     * Finds stored answers closest to [question], best match first.
     * Score = number of matched keywords. The UI shows them 3 per page with a
     * Next button. A Fatwa entry reaches the top ranks when its keywords
     * overlap the question — that is how a Fatwa attaches next to a direct
     * answer that does not fully cover the question.
     */
    // Fix 288 (search speed, owner order 3 Dec 2026): the blocking
    // Gemini rerank (2-8s typical, up to 25s at timeouts) used to hold
    // up every search — the dialog showed nothing until it landed.
    // search() is split: searchKeyword() returns the keyword-ordered
    // results at once (the dialog shows them immediately) and
    // rerankAnswers() runs after in the background, re-sorting only
    // while the query hasn't changed. Same entries, same final order —
    // only the wait is gone. A history tap or repeated query hits the
    // in-memory cache instead of re-reading Firestore.
    suspend fun searchKeyword(question: String): QaSearchOutcome {
        val key = cacheKey(question)
        // Round 17 Area C (P3): the access-ordered LRU mutates
        // on get — concurrent searches raced it unsynchronized.
        synchronized(searchCache) { searchCache[key] }?.let { cached ->
            // Round 12 Area C (P3-6): backwards clock = stale.
            if (isCacheFresh(cached.atMillis, System.currentTimeMillis(), SEARCH_CACHE_TTL_MILLIS)) {
                return cached.outcome
            }
        }
        val outcome = searchKeywordUncached(question)
        // Round 1 Area C: never cache a miss. A miss while the data
        // was still downloading / not ready (or before an AI/config
        // change) used to stick for the 10-min TTL and keep showing
        // "Not available yet" after the data landed.
        if (!outcome.searchFailed && outcome.entries.isNotEmpty() &&
            !outcome.dataNotReady && !outcome.downloading
        ) {
            synchronized(searchCache) {
                searchCache[key] = CachedSearch(outcome, System.currentTimeMillis())
            }
        }
        return outcome
    }

    private suspend fun searchKeywordUncached(question: String): QaSearchOutcome {
        val tokens = tokenize(question)
        if (tokens.isEmpty()) {
            // Round 10 Area C (P3-3): a stopword/punctuation-only
            // question tokenizes to nothing and used to return a
            // plain miss (dataNotReady=false) — while the data was
            // still downloading the dialog showed "Not available
            // yet" and logged the question as unanswered. Report
            // the real readiness state, exactly like a tokened
            // search, so the dialog shows the downloading line
            // and never logs.
            return QaSearchOutcome(
                dataNotReady = !LocalDataSync.isStarterReady(localDb),
                downloading = !LocalDataSync.isBooksReady(localDb)
            )
        }
        // Round 20 Area C (P3-1): raw forms ride along for
        // the scorer's genericity judge.
        return searchWithTokens(tokens, rawQueryTokens(question))
    }

    // Fix 301: the keyword fetch + score, split out so Stage 2a can run
    // a SECOND pass with AI-understood terms through the exact same
    // scorer — the pass is decisive by the same gate (Fix 296).
    // aiFindable is true whenever the result is NOT decisive (and the
    // read did not fail), including an empty result — the dialog's
    // background Stage 2 runs on it.
    private suspend fun searchWithTokens(
        tokens: List<String>,
        rawTokens: List<String> = emptyList()
    ): QaSearchOutcome {
        // Fix 303: the starter file may not have landed yet (first
        // seconds after install — it is bundled, so this is only the
        // import window) — the caller shows the downloading line
        // instead of "Not available yet" and does NOT log the question
        // as unanswered.
        val dataNotReady = !LocalDataSync.isStarterReady(localDb)
        // Fix 303 (owner spec 15:06): while File B (books catalog)
        // is still downloading, ANY search shows the downloading line.
        val downloading = !LocalDataSync.isBooksReady(localDb)
        // Single-field whole-word LIKE over the padded keywordsNorm
        // text only (Fix 303 — the Room equivalent of the old
        // single-field array-contains-any). The active flag is
        // filtered in code below.
        // Fix 277 (B-NEW-23): the stored read is wrapped — a read
        // failure used to throw out of search(). Now it returns an
        // empty outcome with searchFailed = true (below), so the
        // caller shows "Could not search right now" instead of "Not
        // available yet" and skips the unanswered log. (Round 13
        // scope change, owner order 3 Dec 15:17 PKT — DI live search
        // OFF: the old live-DI fallback this comment pointed at is
        // removed.)
        val fetched: List<QaEntry>? = runCatchingCancellable {
            // Fix 322 Step 10: two-stage fetch — the OR + LIMIT 30 fetch
            // in file order crowded exact answers out ("wazu ka tareeqa":
            // 58 OR matches, the only 2-token match sits past position
            // 30, so the result was empty). Stage 1 fetches the
            // ALL-tokens matches first; stage 2 fills with the old OR
            // fetch only when stage 1 is short. Single-token queries skip
            // stage 2 (AND == OR there). A stage 2 throw never loses
            // stage 1 (its own runCatching); a stage 1 throw still
            // reports the read as failed, exactly as before.
            val stage1 = qaDao.searchByTokens(
                buildTokenQuery("local_qa", "keywordsNormText", tokens, MAX_RESULTS, matchAll = true)
            ).map { it.toQaEntry() }
            val mainFetch = if (tokens.size <= 1 || stage1.size >= MAX_RESULTS) {
                stage1
            } else {
                val stage2 = runCatchingCancellable {
                    qaDao.searchByTokens(
                        buildTokenQuery(
                            "local_qa", "keywordsNormText", tokens,
                            MAX_RESULTS - stage1.size,
                            excludeIds = stage1.map { it.id }
                        )
                    ).map { it.toQaEntry() }
                }.getOrDefault(emptyList())
                (stage1 + stage2).distinctBy { it.id }
            }
            // Durood in Ask (owner order 12 Dec 2026 — Roman mein
            // likhe to bhi aaye): the durood rows sit after the
            // starter Q&As in row order, so a common token skeleton
            // ("zm" = azeemiya/azam inside starter phrase keywords)
            // fills the LIMIT before any durood is fetched. Merge a
            // category-scoped AND fetch after the main fetch so the
            // durood always reaches the scorer; the scorer and its
            // ranking are untouched, and a failure here never loses
            // the main fetch.
            val duroodFetch = runCatchingCancellable {
                val andFetch = qaDao.searchByTokens(
                    buildTokenQueryForCategory(
                        "local_qa", "keywordsNormText",
                        LocalDataSync.DUROOD_CATEGORY, tokens, MAX_RESULTS
                    )
                ).map { it.toQaEntry() }
                if (tokens.size <= 1 || andFetch.size >= MAX_RESULTS) {
                    andFetch
                } else {
                    // OR fill, same shape as the main fetch's stage 2:
                    // a filler word ("wala" in "shifa wala durood")
                    // must not keep the durood out entirely. The
                    // scorer's floor still decides what is shown.
                    val orFetch = runCatchingCancellable {
                        qaDao.searchByTokens(
                            buildTokenQueryForCategory(
                                "local_qa", "keywordsNormText",
                                LocalDataSync.DUROOD_CATEGORY, tokens,
                                MAX_RESULTS - andFetch.size, matchAll = false,
                                excludeIds = andFetch.map { it.id }
                            )
                        ).map { it.toQaEntry() }
                    }.getOrDefault(emptyList())
                    (andFetch + orFetch).distinctBy { it.id }
                }
            }.getOrDefault(emptyList())
            (mainFetch + duroodFetch).distinctBy { it.id }
        }.getOrNull()
        // Fix 282 (R12-B-P2-3): a null list means the stored read
        // THREW — remember it, so the outcome below can tell "read
        // failed" from "read empty".
        val storedFailed = fetched == null
        // Fix 292: match on the NORMALIZED keywords — the query tokens
        // are normalized in tokenize(), so "chnda" meets the stored
        // "chanda" as "chnd" instead of matching nothing and letting a
        // generic token ("jaiz") hijack the results with off-topic
        // answers. The scorer is scoreQaEntries (shared with Stage 2a).
        val scoredList = scoreQaEntries(fetched.orEmpty(), tokens, rawTokens)
        // Fix 288: no rerank here — the caller shows this keyword order
        // at once and reranks in the background (rerankAnswers). A
        // decisive keyword result skips the rerank entirely: top score
        // at least 2x the second, or a top match of 4+ keywords, means
        // Gemini has nothing to add. < 2 entries never reranks either.
        val entries = scoredList.map { (entry, _) -> entry }
        if (entries.isNotEmpty()) {
            val top = scoredList.first().second
            val second = scoredList.getOrNull(1)?.second ?: 0
            // Fix 296 (owner 4 Dec 2026 — full test before final send): a
        // 2-vs-1 keyword margin is NOT decisive — one shared stem
        // (e.g. "deen"/"dena" both normalize to "dn") can put a wrong
        // book 2-vs-1 over the right one and skip the rerank entirely.
        // Decisive now needs a top score of 4+, or 3+ at twice the
        // second — a weak margin always goes to the Gemini rerank.
        val decisive = top >= 4 || (scoredList.size >= 2 && top >= 3 && top >= 2 * second)
            return QaSearchOutcome(
                entries = entries,
                rerankable = !decisive && entries.size >= 2,
                aiFindable = !decisive,
                dataNotReady = dataNotReady,
                downloading = downloading
            )
        }
        // Round 13 (owner order 3 Dec 15:17 PKT — DI live search OFF):
        // no stored answer means "Not available yet" — the live
        // Dawat-e-Islami fallback is removed. searchFailed is true
        // only when the stored read above failed, so the caller can
        // show "Could not search right now" and skip the unanswered
        // log instead of treating an infra failure as "no answer".
        // Fix 303: when the starter file has not landed, the answer
        // is "downloading" — aiFindable is false so Stage 2 does not
        // run on an empty index.
        // Fix 322 Step 12: the gate above missed the books-download
        // case — dataNotReady can be false while downloading is true,
        // and Stage 2 would run on an empty index. Gate on both.
        return QaSearchOutcome(
            entries = emptyList(),
            searchFailed = storedFailed,
            aiFindable = !storedFailed && !dataNotReady && !downloading,
            dataNotReady = dataNotReady,
            downloading = downloading
        )
    }

    /**
     * Reads one stored entry by id — for the "View Durood" button, which
     * opens the linked Durood entry's own Arabic text. Null when the id
     * does not exist or the entry carries no text at all.
     * Round 32 Area C (P4-4): 58 of the 136 Durood entries
     * are fazilat-only (no Arabic text on the poster) —
     * the old duroodTextAr gate returned null for every
     * one, so tapping their name only toasted "not added
     * yet" although the fazilat text is stored in the
     * answer. An entry with either text opens; the dialog
     * shows the fazilat when there is no Arabic.
     */
    suspend fun getById(id: String): QaEntry? {
        if (id.isBlank()) return null
        // Fix 303 (local search): Room single-row fetch.
        val entry = runCatchingCancellable {
            qaDao.getById(id)?.toQaEntry()
        }.getOrNull() ?: return null
        if (!entry.active ||
            (entry.duroodTextAr.isBlank() && entry.answer.isBlank())
        ) return null
        return entry
    }

    // Fix 293 (owner 4 Dec 2026): "More on this topic" — every
    // question of one book, for the topic button under an answer card.
    // Fix 312: filtered to the asked topic when a query is passed —
    // see the filter below; a blank query keeps every question.
    // Single-field where, ORDER BY id in the DAO. Round 1 Area C: no
    // 300 cap — the largest book has 1,097 questions, and the cap cut
    // the topic list (and its topic filter) to the first 300.
    // A failed read returns an empty list (the caller shows
    // "Not available yet"); it never throws out of the dialog.
    suspend fun getQuestionsByBook(
        bookName: String,
        query: String = "",
        currentId: String = ""
    ): List<QaTopicRow> {
        if (bookName.isBlank()) return emptyList()
        // Fix 303 (local search): Room equality fetch on bookName,
        // uncapped (see DAO). The topic filter below runs over the
        // whole book, not a truncated prefix.
        // Round 17 Area C (P3): the mapping/sort/filter below
        // ran OUTSIDE the guard — a throw there crashed the
        // Ask topic path. The whole read is guarded now; a
        // failure is the documented empty list.
        return runCatchingCancellable {
            getQuestionsByBookGuarded(bookName, query, currentId)
        }.getOrDefault(emptyList())
    }

    private suspend fun getQuestionsByBookGuarded(
        bookName: String,
        query: String,
        currentId: String
    ): List<QaTopicRow> {
        val rows = qaDao.getByBookName(bookName)
        // Fix 298: Room guarantees no order — sort the rows by their
        // numeric suffix in code, or "More on this topic" shows
        // jumbled. (Plain lexicographic sort misorders _999 vs _1000;
        // the suffix is the book's own question number.)
        val all = rows.mapNotNull { row ->
            val entry = row.toQaEntry()
            if (!entry.active || entry.question.isEmpty() || entry.answer.isEmpty()) return@mapNotNull null
            QaTopicRow(
                id = entry.id,
                title = entry.title,
                titleEn = entry.titleEn,
                titleAr = entry.titleAr,
                question = entry.question,
                questionUr = entry.questionUr,
                questionEn = entry.questionEn,
                questionAr = entry.questionAr
            )
        }.sortedBy { it.id.substringAfterLast("_").toIntOrNull() ?: Int.MAX_VALUE }
        // Fix 312 (owner 6 Dec 2026 — the topic list showed the
        // rivers-of-Jannah question for a "namaz ka tareeqa" search):
        // the topic list is the book's questions, but only the ones ON
        // the asked topic. A row stays when the query's words hit its
        // own question/title, or when it is the entry the user just
        // opened (so the list is never empty around the open answer).
        // A blank query keeps the old unfiltered list. Zero on-topic
        // rows is an empty list — the dialog shows "Not available yet"
        // there, never an off-topic question.
        if (query.isBlank()) return all
        val tokens = tokenize(query)
        if (tokens.isEmpty()) return all
        return all.filter { row ->
            row.id == currentId || topicRowHits(row, tokens) >= 1
        }
    }

    // Fix 312: how many query tokens appear in a topic row's own
    // question/title words — the same normalized words the scorer
    // uses, minus the keyword list the light rows do not carry.
    // Round 25 Area C (P3): every language's question counts, like
    // the scorer — questionEn/questionAr included.
    internal fun topicRowHits(row: QaTopicRow, tokens: List<String>): Int {
        val words = storedScorerWords(
            row.question + " " + row.questionUr + " " +
                row.questionEn + " " + row.questionAr + " " +
                row.title + " " + row.titleEn + " " + row.titleAr
        )
        return tokens.count { it in words }
    }

    // Round 15 Area C (P3-2): stored-side words keep a single
    // digit, like tokenize() does on the query side — the old
    // length>=2 filter dropped a stored "5" (question, book
    // name, topic row), so the query token "5" could never hit
    // it and the entry lost its qHits/bHits/topic credit. A
    // single LETTER still drops (stopword noise), as before.
    internal fun storedScorerWords(text: String): Set<String> =
        storedRawWords(text)
            .map { normalizeToken(it) }
            .toSet()

    // Round 20 Area C (P3-1): stored-side words in their
    // RAW form (airaab folded, digits folded, glued Urdu
    // years split — P3-4 — stopwords dropped, NO skeleton),
    // the judge for generic-collision skeletons in
    // scoreQaEntries. storedScorerWords is this set
    // skeletonized, so the two can never drift.
    internal fun storedRawWords(text: String): Set<String> =
        // Round 19 Area C (P3-4): stored side folds airaab
        // the same way (see tokenize).
        stripArabicDiacritics(normalizeUrduDigits(text.lowercase()))
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .flatMap { splitGluedCalendarYearToken(it) }
            .filter {
                it.isNotEmpty() &&
                    (it.length >= 2 || it.all { c -> c.isDigit() }) &&
                    it !in STOPWORDS
            }
            .toSet()

    // Fix 293: one stored entry by id, for a topic-list tap. Unlike
    // getById() — which is Durood-gated (null without duroodTextAr) —
    // this returns any active entry, so a tapped topic question always
    // opens its answer card.
    suspend fun getEntryById(id: String): QaEntry? {
        if (id.isBlank()) return null
        // Fix 303 (local search): Room single-row fetch.
        val entry = runCatchingCancellable {
            qaDao.getById(id)?.toQaEntry()
        }.getOrNull() ?: return null
        if (!entry.active) return null
        return entry
    }

    // Fix 253: AI rerank (bayan/topic-pack) — when the AI is on and
    // available, Gemini orders the stored answers best-first for the
    // question (best ahadith + waqiat first for a bayan topic). It only
    // orders stored entries, never writes text. Any failure keeps the
    // keyword order; items the AI leaves out stay at the end.
    // Fix 288: now PUBLIC and called by the dialog AFTER the keyword
    // results are already on screen — the dialog guards staleness (a
    // rerank that lands after a newer search is dropped), so this
    // function itself stays a pure reorder of the given entries.
    suspend fun rerankAnswers(question: String, entries: List<QaEntry>): List<QaEntry> {
        if (entries.size < 2 || !GeminiBookSuggest.isAvailable()) return entries
        val config = runCatchingCancellable { QaConfigStore.fetch(context) }.getOrDefault(QaConfig(aiEnabled = false))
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

    // Fix 301 (AI search stage 2, owner 4 Dec 2026 — "keyword pehle, na
    // mile to AI dhoonde"): the background AI-find step. The dialog
    // runs it when Stage 1 was NOT decisive (aiFindable) — including
    // when Stage 1 found nothing at all.
    // 2a: Gemini understands the query (Urdu script, Roman Urdu or
    // English) and returns search terms → a SECOND keyword pass
    // through the same scorer; a decisive second pass wins at once.
    // 2b: the wider pool (second-pass + first-pass entries, dedup,
    // cap 30) goes through the normal rerank (§3b). Only stored
    // entries ever come back — an AI id that is not in the pool is
    // dropped by rerankAnswers/parseUnderstood. Any failure returns
    // the given entries unchanged; never throws.
    suspend fun aiFindAnswers(question: String, entries: List<QaEntry>): List<QaEntry> {
        if (!GeminiBookSuggest.isAvailable()) return entries
        val config = runCatchingCancellable { QaConfigStore.fetch(context) }.getOrDefault(QaConfig(aiEnabled = false))
        if (!config.aiEnabled) return entries
        return try {
            val found = GeminiBookSuggest.understandQuery(
                question,
                entries.map { it.id to it.question },
                config.aiAskFindInstruction
            )
            var pool = entries
            if (found.terms.isNotEmpty()) {
                val termsText = found.terms.joinToString(" ")
                val second = searchWithTokens(
                    tokenize(termsText), rawQueryTokens(termsText)
                )
                if (second.entries.isNotEmpty()) {
                    // A decisive second pass is the answer — same rule
                    // as Stage 1 (Fix 296): no rerank needed.
                    if (!second.aiFindable) return second.entries
                    pool = (second.entries + entries).distinctBy { it.id }.take(MAX_RESULTS)
                }
            }
            if (pool.size < 2) return pool
            // 2b: the wider pool through the normal rerank (§3b). The
            // AI's own id picks order the pool only when the rerank
            // changes nothing (e.g. it failed) — otherwise the rerank
            // rules, exactly as before.
            val ranked = rerankAnswers(question, pool)
            if (found.ids.isEmpty() || ranked.map { it.id } != pool.map { it.id }) return ranked
            val byId = ranked.associateBy { it.id }
            val picked = found.ids.mapNotNull { byId[it] }
            picked + ranked.filter { it.id !in found.ids.toSet() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Round 3 Area C: never swallow cancellation.
            throw e
        } catch (e: Exception) {
            entries
        }
    }

    /**
     * Logs a question nobody could answer yet — question text only, no
     * identity — so the owners see what to add next. Best effort: a logging
     * failure must never block the answer screen.
     */
    // Fix 303 (owner spec 15:06): the 40-minute promise — a genuine
    // miss is logged so the owner + Muse can see what was asked and
    // add it within 30 minutes. type is "question" for an Ask miss
    // and "book" for a Book Finder miss (same collection, same
    // fields). Only ever called once the download is complete — a
    // miss during the download is a "wait" state, not a miss.
    suspend fun logUnanswered(question: String, type: String = "question") {
        // Round 11 Area C (P2-1): bounded — offline, Firestore's
        // set().await can hang until reconnect, and this log must
        // never freeze the search UI behind it. The write itself
        // stays queued in Firestore's local cache on timeout.
        // Round 11 Area C (P3-5): runCatchingCancellable — a
        // cancelled caller stays cancelled.
        runCatchingCancellable {
            val nowMillis = System.currentTimeMillis()
            withTimeoutOrNull(UNANSWERED_LOG_TIMEOUT_MILLIS) {
                firestore.collection("qa_unanswered")
                    .document(unansweredLogId(nowMillis)).set(
                        mapOf(
                            "questionText" to question.truncateSurrogateSafe(500),
                            "askedAtMillis" to nowMillis,
                            // Bounded to the two values the rules
                            // allow — anything else logs as a question.
                            "type" to normalizedUnansweredType(type)
                        )
                    ).await()
            }
        }
    }

}
