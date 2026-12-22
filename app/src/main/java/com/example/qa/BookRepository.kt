package com.example.qa

import android.content.Context
import com.example.data.local.AppDatabase
import com.example.data.local.BOOK_VOLUME_ORDINAL_PATTERN
import com.example.data.local.BOOK_VOLUME_ORDINAL_WORD_SET
import com.example.data.local.combinedLikePhraseBody
import com.example.data.local.BOOK_VOLUME_WORD_PATTERN
import com.example.data.local.BOOK_VOLUME_REVERSED_WORD_PATTERN
import com.example.data.local.BOOK_VOLUME_REVERSED_SINGULAR_PATTERN
import com.example.data.local.BOOK_VOLUME_WORD_NUMBER_GAP
import com.example.data.local.BOOK_VOLUME_EXPONENT_TAIL_GUARD
import com.example.data.local.BOOK_VOLUME_CAPTURE_LOOKBEHIND
import com.example.data.local.BOOK_VOLUME_COMBINED_SEPARATOR_PATTERN
import com.example.data.local.SHARED_BRACKET_PAIRS
import com.example.data.local.SHARED_LABEL_SEPARATOR_CHARS
import com.example.data.local.cleanNullText
import com.example.data.local.cleanNullTextOrNull
import com.example.data.local.combinedBookVolumeNumbers
import com.example.data.local.isCombinedLikeBookVolume
import com.example.data.local.titleHasCombinedLikeBookVolume
import com.example.data.local.unsafeCombinedBookVolumeKey
import com.example.data.local.titleCombinedBookVolumeNumbers
import com.example.data.local.MAX_BOOK_VOLUME
import com.example.data.local.SEARCH_NUMBER_WORDS
import com.example.data.local.boundedBookVolumeNumber
import com.example.data.local.LocalBookEntity
import com.example.data.local.buildAudienceDarjaQuery
import com.example.data.local.buildTokenQuery
import com.example.data.local.calendarYearKeywordParts
import com.example.data.local.normalizeKeywords
import com.example.data.local.normalizeUrduDigits
import com.example.data.local.normalizeVolumeDigits
import com.example.data.local.foldVolumeListSeparators
import com.example.data.local.ordinalBookVolumeNumber
import com.example.data.local.ordinalPairBookVolumeNumbers
import com.example.data.local.splitGluedCalendarYearToken
import com.example.data.local.stripArabicDiacritics
import com.example.data.local.buildTokenQueryForType
import java.util.Locale
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

// Fix 249 (Book PDF Finder, 2 Dec 2026): cloud book search.
// Fix 303 (local search, owner order 5 Dec 2026): the index lives on
// the PHONE now (Room local_books), downloaded as versioned gzipped
// JSON from GitHub — Firestore's 50k/day free read quota is Durood-
// only, so search costs zero reads and works offline. The PDFs
// themselves stay on Drive, never in Firestore and never in the app.
// Same keyword matching as before (whole-word fetch + prefix scorer),
// same filters, same order — only the fetch changed (Room instead of
// a Firestore query), never the ranking. (Fix 299: a darja query
// fetches by equality on darja [+ type] + orderBy createdAt desc —
// the Room DAO mirrors it exactly.)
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
    // Fix 294: the book's topic ("Seerat", "Fiqh", "Tafseer", ...) —
    // the topic button searches by it. Blank until the topic backfill
    // lands (DI category_name for DI books, title mapping for Drive
    // books); the dialog derives the topic from the title meanwhile
    // (topicQueryFor), so the button works on today's data already.
    val topic: String = "",
    // Fix 295: the book's darja (Dars-e-Nizami year) as the Urdu stage
    // label — "عامہ اول" (1st year) ... "عالمیہ دوم" (8th year),
    // "تخصص فی الفقہ" (specialization). Blank until the darja backfill
    // lands (copied from yearUr / the Drive folder); the filter falls
    // back to year/yearUr and to the title/keywords meanwhile, so the
    // button works on today's data already for most nisaab books.
    val darja: String = "",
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
    val rerankable: Boolean = true,
    // Fix 301 (AI search stage 2, owner 4 Dec 2026 — "keyword pehle, na
    // mile to AI dhoonde"): true whenever Stage 1 was NOT decisive
    // (and the stored read did not fail), except set requests (volume
    // order is the order). The dialog runs the background AI find on
    // it (rerankBooks: second keyword pass with AI terms, then the
    // rerank). False on a decisive result, a set request, and a
    // failed read. (A miss runs Stage 2a synchronously inside
    // searchKeywordUncached instead — empty results never reach the
    // dialog's background step.)
    val aiFindable: Boolean = false,
    // Fix 303 (local search): true when the books file has not
    // downloaded yet (first launch, or offline) — the caller shows
    // the downloading line ("Downloading, please wait.") instead of
    // "Not available yet" and does NOT log the request as unanswered.
    val dataNotReady: Boolean = false
)

// Words that mean "I want the book / PDF itself".
private val BOOK_WORDS = setOf(
    "pdf", "book", "books", "kitab", "kitaab", "sharh", "sharah",
    "notes", "note", "download", "guide", "paper", "papers", "link",
    "شرح", "شروحات", "شروح", "نوٹس", "نوتس", "نوٹ", "پیپر", "پیپرز",
    // Round 56 Area C (F16): parcha / sharha
    // spellings route like paper / sharh.
    "parcha", "sharha", "sharaah", "پرچہ", "پرچے",
    // Round 57 Area C (F16): parche /
    // parchay / shuroohat and the Urdu
    // plurals route like their stems.
    "parche", "parchay", "shuroohat",
    "پرچوں", "کتابیں", "شرحیں",
    "گائیڈ", "کتاب", "لنک", "ڈاؤن", "لوڈ",
    // Round 59 Area C (F10): BOOK_WORDS
    // parity — kutub / ebook /
    // sharhein / sawalnama / نوٹوں and
    // the new type spellings route
    // like their stems.
    "kutub", "ebook", "e-book",
    "sharhein", "sawalnama", "نوٹوں",
    "kitabein", "kitabain", "kitaabon",
    "کتابوں", "sharhain", "sharhon",
    "شرحوں", "sawal-naama",
    // Round 60 Area C (F10):
    // BOOK_WORDS parity — risala /
    // majmua / hashiya / matan /
    // kitabcha and the English
    // guidebook kin route like their
    // stems.
    "risala", "risalay", "risale",
    "risalon", "رسالہ", "رسالے",
    "رسالوں", "majmua", "مجموعہ",
    "hashiya", "hashiye", "حاشیہ",
    "حاشیے", "matan", "mutun",
    "متن", "متون", "kitabcha",
    "کتابچہ", "guidebook",
    "handbook", "workbook",
    "textbook", "manual",
    "pamphlet", "booklet",
    // Round 61 Area C (F10):
    // BOOK_WORDS parity — حواشی /
    // hawashi, رسائل / rasail,
    // مجموعات / majmuaat route like
    // their stems.
    "حواشی", "hawashi", "رسائل",
    "rasail", "مجموعات", "majmuaat",
    // Round 62 Area C (F10):
    // BOOK_WORDS parity — shuroh /
    // hawashii route like their
    // stems (شروح already here).
    "shuroh", "hawashii",
    // Round 63 Area C (F10):
    // BOOK_WORDS parity — shurooh /
    // shuroo / کتب / kitaabein /
    // kitabon / e_book / سوالنامہ
    // route like their stems.
    "shurooh", "shuroo", "کتب",
    "kitaabein", "kitabon",
    "e_book", "سوالنامہ",
    // Round 64 Area C (F9):
    // BOOK_WORDS parity —
    // kitaabain / kitaabcha /
    // risalaat / رسالات /
    // hashiyaat / sawaalnama
    // route like their stems
    // (bare kitaab hard-filter
    // owner-decision untouched).
    "kitaabain", "kitaabcha",
    "risalaat", "رسالات",
    "hashiyaat", "sawaalnama"
)

// Words that mean "this is a question, give me the answer".
private val QUESTION_WORDS = setOf(
    "kya", "kia", "kaise", "kaisa", "kyun", "kyon", "kab", "kahan",
    "kaun", "kis", "kisne", "kisko", "kitna", "kitni", "kya hai",
    "what", "how", "why", "when", "where", "who", "which", "should",
    "کیا", "کیسے", "کیوں", "کب", "کہاں", "کون", "کس", "کتنا", "کیسا"
)

// Round 1 Area C: trigger words must match as WORDS, not substrings
// — "ula" inside "Ghulam" parsed a darja-1 filter, "note" inside
// "notebook" forced the notes type, "all" inside "Allah"/"small"
// plus a jild word faked a set request, "how" inside "show" faked a
// question. Latin triggers get letter/digit boundaries (hyphen and
// space count as boundaries, so "bahar-e-shariat" still tokenises);
// allowPlural also accepts a trailing s/es ("guides", "downloads")
// but never another word glued on ("notebook"). Urdu/Arabic-script
// triggers keep substring matching: their plurals attach to the stem
// (کتاب -> کتابیں) and a boundary rule would miss them.
internal fun containsWordTrigger(
    text: String,
    trigger: String,
    allowPlural: Boolean = false
): Boolean {
    // Round 20 Area C (P3-5): airaab folds on BOTH sides,
    // here in the one trigger matcher every routing parse
    // shares (book/question words, type, darja, audience,
    // set/volume). The query side was raw, so a vocalised
    // شَرْح / پِیپر / کِتاب / کَیَا never contained the bare
    // trigger شرح / پیپر / کتاب / کیا and the request was
    // misrouted; a vocalised stored trigger (اولیٰ) likewise
    // never met a bare query. Display text is untouched —
    // this is matching only.
    val lower = stripArabicDiacritics(text.lowercase(Locale.ROOT))
    val needle = stripArabicDiacritics(trigger.lowercase(Locale.ROOT))
    if (needle.isEmpty()) return false
    if (needle.any { it.code > 127 }) return lower.contains(needle)
    val pattern = needle.split(" ").joinToString("\\s+") { Regex.escape(it) }
    val plural = if (allowPlural) "(?:s|es)?" else ""
    return Regex("(?<![a-z0-9])$pattern$plural(?![a-z0-9])").containsMatchIn(lower)
}

// Round 45 Area C: Arabic-script TYPE triggers
// segment-judge like the audience words, never
// bare substring — حل inside حلال / محل parsed
// requestedType=guide, so "رزق حلال اور سود" was
// hard-filtered to guides and the shipped حلال
// books (and the محل notes) were excluded whole.
// A standalone حل (الحل / وحل / حل کا) is still
// guide; حلال / محل / حلول are not. The same
// segment rule covers شرح / نوٹ / پیپر / گائیڈ:
// article/conjunction prefixes and inflection /
// glued-postposition suffixes count, a different
// lexeme glued on either side does not.
internal fun containsArabicSegmentTrigger(
    text: String,
    trigger: String
): Boolean {
    val folded = stripArabicDiacritics(
        text.lowercase(Locale.ROOT)
    )
    val needle = stripArabicDiacritics(
        trigger.lowercase(Locale.ROOT)
    )
    if (needle.isEmpty()) return false
    if (needle.all { it.code <= 127 }) {
        return containsWordTrigger(text, trigger)
    }
    var from = 0
    while (true) {
        val at = folded.indexOf(needle, from)
        if (at < 0) return false
        var segStart = at
        while (segStart > 0 &&
            folded[segStart - 1].isLetterOrDigit()
        ) segStart--
        var segEnd = at + needle.length
        while (segEnd < folded.length &&
            folded[segEnd].isLetterOrDigit()
        ) segEnd++
        val prefix = folded.substring(segStart, at)
        val suffix = folded.substring(
            at + needle.length, segEnd
        )
        val prefixOk = prefix.isEmpty() ||
            prefix in setOf(
                "ال", "لل", "ل", "و", "بال", "وال", "فال"
            ) ||
            (prefix.length <= 3 &&
                prefix.all { it in "وفبکل" }) ||
            (prefix.length <= 3 &&
                (prefix.endsWith("ال") ||
                    prefix.endsWith("لل"))) ||
            prefix.endsWith("ہال") ||
            prefix.endsWith("ہلل")
        // Round 46 Area C: حلی (suffix ی on حل) is
        // its own adjective, never a guide request
        // — the generic ی inflection suffix read
        // it guide and hard-filtered the query.
        val suffixOk = suffix in setOf(
            "", "یں", "وں", "ات", "ز", "س",
            "کی", "کے", "کا", "کو", "میں", "سے",
            "پر", "نے", "تک", "بھی", "والی",
            "والے", "والا"
        ) || (suffix == "ی" && needle != "حل")
        if (prefixOk && suffixOk) return true
        from = at + 1
    }
}

fun isBookRequest(query: String): Boolean {
    return BOOK_WORDS.any { containsWordTrigger(query, it, allowPlural = true) }
}

fun isQuestionText(query: String): Boolean {
    val lower = query.lowercase(Locale.ROOT)
    return lower.contains("?") || lower.contains("؟") ||
        QUESTION_WORDS.any { containsWordTrigger(query, it) }
}

// Round 44 Area C (F3): ONE type-synonym table for
// the query side (requestedType) and the import
// side (LocalDataSync.canonicalImportType). The
// tables drifted: the query read sharah -> sharh
// and حل -> guide, but a row imported with type
// "sharah" / "حل" / "hal" stored non-canonical
// and missed every DAO type equality whole.
// Priority order is the query order (sharh, notes,
// past_paper, guide); "book" is import-only — a
// bare "book" query asks for no type filter.
internal data class BookTypeSynonym(
    val canonical: String,
    val synonym: String,
    val allowPlural: Boolean = false,
    val queryTrigger: Boolean = true
)

internal val BOOK_TYPE_SYNONYMS: List<BookTypeSynonym> =
    listOf(
        BookTypeSynonym("sharh", "شرح"),
        BookTypeSynonym("sharh", "شروح"),
        BookTypeSynonym("sharh", "شروحات"),
        BookTypeSynonym("sharh", "sharh", allowPlural = true),
        BookTypeSynonym("sharh", "sharah", allowPlural = true),
        BookTypeSynonym("sharh", "shurooh"),
        BookTypeSynonym("sharh", "shuroo"),
        // Round 56 Area C (F16): sharha /
        // sharaah canonicalise + query like
        // sharah.
        BookTypeSynonym(
            "sharh", "sharha", allowPlural = true
        ),
        BookTypeSynonym(
            "sharh", "sharaah", allowPlural = true
        ),
        // Round 57 Area C (F16):
        // shuroohat / شرحیں canonicalise
        // + query like شروحات.
        BookTypeSynonym(
            "sharh", "shuroohat",
            allowPlural = true
        ),
        BookTypeSynonym("sharh", "شرحیں"),
        // Round 58 Area C (F10): sharhein
        // names the sharh type.
        BookTypeSynonym(
            "sharh", "sharhein",
            allowPlural = true
        ),
        // Round 59 Area C (F10):
        // sharhain / sharhon / شرحوں
        // name the sharh type.
        BookTypeSynonym(
            "sharh", "sharhain",
            allowPlural = true
        ),
        BookTypeSynonym(
            "sharh", "sharhon",
            allowPlural = true
        ),
        BookTypeSynonym("sharh", "شرحوں"),
        // Round 60 Area C (F10):
        // hashiya / hashiye / حاشیہ /
        // حاشیے name the sharh type.
        BookTypeSynonym(
            "sharh", "hashiya",
            allowPlural = true
        ),
        BookTypeSynonym(
            "sharh", "hashiye",
            allowPlural = true
        ),
        BookTypeSynonym("sharh", "حاشیہ"),
        BookTypeSynonym("sharh", "حاشیے"),
        // Round 61 Area C (F10):
        // حواشی / hawashi name the
        // sharh type.
        BookTypeSynonym("sharh", "حواشی"),
        BookTypeSynonym(
            "sharh", "hawashi",
            allowPlural = true
        ),
        // Round 62 Area C (F10):
        // shuroh / hawashii name the
        // sharh type.
        BookTypeSynonym(
            "sharh", "shuroh",
            allowPlural = true
        ),
        BookTypeSynonym(
            "sharh", "hawashii",
            allowPlural = true
        ),
        BookTypeSynonym("notes", "نوٹس"),
        BookTypeSynonym("notes", "نوتس"),
        BookTypeSynonym("notes", "نوٹ"),
        // Round 58 Area C (F10): نوٹوں
        // (oblique plural) is notes.
        BookTypeSynonym("notes", "نوٹوں"),
        BookTypeSynonym("notes", "notes"),
        BookTypeSynonym("notes", "note", allowPlural = true),
        BookTypeSynonym("past_paper", "پیپر"),
        BookTypeSynonym("past_paper", "پیپرز"),
        BookTypeSynonym(
            "past_paper", "paper", allowPlural = true
        ),
        BookTypeSynonym(
            "past_paper", "past_paper",
            allowPlural = true
        ),
        // Round 56 Area C (F16): پرچہ / پرچے /
        // parcha is the past paper, canonical
        // + query.
        BookTypeSynonym("past_paper", "پرچہ"),
        BookTypeSynonym("past_paper", "پرچے"),
        BookTypeSynonym(
            "past_paper", "parcha",
            allowPlural = true
        ),
        // Round 57 Area C (F16): parche /
        // parchay / پرچوں past paper.
        BookTypeSynonym(
            "past_paper", "parche",
            allowPlural = true
        ),
        BookTypeSynonym(
            "past_paper", "parchay",
            allowPlural = true
        ),
        BookTypeSynonym("past_paper", "پرچوں"),
        // Round 58 Area C (F10):
        // سوالنامہ / sawalnama and
        // question paper / test paper
        // name the past paper (underscore
        // twins for the import fold).
        BookTypeSynonym("past_paper", "سوالنامہ"),
        BookTypeSynonym(
            "past_paper", "sawalnama",
            allowPlural = true
        ),
        BookTypeSynonym(
            "past_paper", "question paper",
            allowPlural = true
        ),
        BookTypeSynonym(
            "past_paper", "question_paper",
            allowPlural = true
        ),
        BookTypeSynonym(
            "past_paper", "test paper",
            allowPlural = true
        ),
        BookTypeSynonym(
            "past_paper", "test_paper",
            allowPlural = true
        ),
        // Round 59 Area C (F10): exam /
        // model / guess / old paper and
        // sawal-naama name the past
        // paper (underscore twins for
        // the import fold).
        BookTypeSynonym(
            "past_paper", "exam paper",
            allowPlural = true
        ),
        BookTypeSynonym(
            "past_paper", "exam_paper",
            allowPlural = true
        ),
        BookTypeSynonym(
            "past_paper", "model paper",
            allowPlural = true
        ),
        BookTypeSynonym(
            "past_paper", "model_paper",
            allowPlural = true
        ),
        BookTypeSynonym(
            "past_paper", "guess paper",
            allowPlural = true
        ),
        BookTypeSynonym(
            "past_paper", "guess_paper",
            allowPlural = true
        ),
        BookTypeSynonym(
            "past_paper", "old paper",
            allowPlural = true
        ),
        BookTypeSynonym(
            "past_paper", "old_paper",
            allowPlural = true
        ),
        BookTypeSynonym(
            "past_paper", "sawal-naama",
            allowPlural = true
        ),
        BookTypeSynonym(
            "past_paper", "sawal_naama",
            allowPlural = true
        ),
        BookTypeSynonym(
            "past_paper", "pastpaper",
            // Round 47 Area C: glued plural
            // pastpapers imported non-canonical
            // (and a pastpapers query asked no
            // type) while past papers canonicalised.
            allowPlural = true
        ),
        BookTypeSynonym("guide", "گائیڈ"),
        BookTypeSynonym("guide", "حل"),
        BookTypeSynonym("guide", "hal"),
        BookTypeSynonym(
            "guide", "solution", allowPlural = true
        ),
        BookTypeSynonym("guide", "guide", allowPlural = true),
        // Round 60 Area C (F10):
        // guidebook / handbook / manual
        // name the guide type.
        BookTypeSynonym(
            "guide", "guidebook",
            allowPlural = true
        ),
        BookTypeSynonym(
            "guide", "handbook",
            allowPlural = true
        ),
        BookTypeSynonym(
            "guide", "manual",
            allowPlural = true
        ),
        BookTypeSynonym(
            "book", "book", allowPlural = true,
            queryTrigger = false
        ),
        // Round 56 Area C (F16): کتاب /
        // kitaab name the book type itself,
        // canonical + query (bare English
        // "book" stays import-only above).
        BookTypeSynonym("book", "کتاب"),
        BookTypeSynonym(
            "book", "kitaab", allowPlural = true
        ),
        // Round 57 Area C (F16): kitab
        // canonicalises like kitaab and
        // is a type TOKEN (TYPE_WORDS
        // derives from this table, so it
        // leaves bookTokens); کتابیں
        // likewise. Bare kitab still asks
        // no hard type filter — "book"
        // stays out of requestedType.
        BookTypeSynonym(
            "book", "kitab", allowPlural = true
        ),
        BookTypeSynonym("book", "کتابیں"),
        // Round 58 Area C (F10): kutub /
        // کتب, kitaabein / kitabon and
        // ebook / e-book name the book
        // type (canonical + token; bare
        // book still asks no hard filter).
        BookTypeSynonym(
            "book", "kutub", allowPlural = true
        ),
        BookTypeSynonym("book", "کتب"),
        BookTypeSynonym(
            "book", "kitaabein",
            allowPlural = true
        ),
        BookTypeSynonym(
            "book", "kitabon",
            allowPlural = true
        ),
        BookTypeSynonym(
            "book", "ebook", allowPlural = true
        ),
        BookTypeSynonym(
            "book", "e-book", allowPlural = true
        ),
        BookTypeSynonym(
            "book", "e_book", allowPlural = true
        ),
        // Round 59 Area C (F10):
        // kitabein / kitabain /
        // kitaabon / کتابوں name the
        // book type (canonical + token;
        // bare kitaab still asks no
        // hard filter — owner rule).
        BookTypeSynonym(
            "book", "kitabein",
            allowPlural = true
        ),
        BookTypeSynonym(
            "book", "kitabain",
            allowPlural = true
        ),
        BookTypeSynonym(
            "book", "kitaabon",
            allowPlural = true
        ),
        BookTypeSynonym("book", "کتابوں"),
        // Round 60 Area C (F10):
        // risala kin / majmua / matan
        // kin / kitabcha / workbook /
        // textbook / pamphlet / booklet
        // name the book type (canonical
        // + token; bare kitaab still
        // asks no hard filter — owner
        // rule).
        BookTypeSynonym(
            "book", "risala",
            allowPlural = true
        ),
        BookTypeSynonym(
            "book", "risalay",
            allowPlural = true
        ),
        BookTypeSynonym(
            "book", "risale",
            allowPlural = true
        ),
        BookTypeSynonym(
            "book", "risalon",
            allowPlural = true
        ),
        BookTypeSynonym("book", "رسالہ"),
        BookTypeSynonym("book", "رسالے"),
        BookTypeSynonym("book", "رسالوں"),
        BookTypeSynonym(
            "book", "majmua",
            allowPlural = true
        ),
        BookTypeSynonym("book", "مجموعہ"),
        BookTypeSynonym(
            "book", "matan",
            allowPlural = true
        ),
        BookTypeSynonym(
            "book", "mutun",
            allowPlural = true
        ),
        BookTypeSynonym("book", "متن"),
        BookTypeSynonym("book", "متون"),
        BookTypeSynonym(
            "book", "kitabcha",
            allowPlural = true
        ),
        BookTypeSynonym("book", "کتابچہ"),
        BookTypeSynonym(
            "book", "workbook",
            allowPlural = true
        ),
        BookTypeSynonym(
            "book", "textbook",
            allowPlural = true
        ),
        BookTypeSynonym(
            "book", "pamphlet",
            allowPlural = true
        ),
        BookTypeSynonym(
            "book", "booklet",
            allowPlural = true
        ),
        // Round 61 Area C (F10):
        // رسائل / rasail, مجموعات /
        // majmuaat name the book type
        // (canonical + token; bare
        // kitaab still asks no hard
        // filter — owner rule).
        BookTypeSynonym("book", "رسائل"),
        BookTypeSynonym(
            "book", "rasail",
            allowPlural = true
        ),
        BookTypeSynonym("book", "مجموعات"),
        BookTypeSynonym(
            "book", "majmuaat",
            allowPlural = true
        ),
        // Round 64 Area C (F9):
        // kitaabain / kitaabcha /
        // risalaat / رسالات name the
        // book type, hashiyaat the
        // sharh type, sawaalnama the
        // past-paper type (canonical
        // + token; bare kitaab still
        // asks no hard filter).
        BookTypeSynonym(
            "book", "kitaabain",
            allowPlural = true
        ),
        BookTypeSynonym(
            "book", "kitaabcha",
            allowPlural = true
        ),
        BookTypeSynonym(
            "book", "risalaat",
            allowPlural = true
        ),
        BookTypeSynonym("book", "رسالات"),
        BookTypeSynonym(
            "sharh", "hashiyaat",
            allowPlural = true
        ),
        BookTypeSynonym(
            "past_paper", "sawaalnama",
            allowPlural = true
        )
    )

// Import lookup over the shared table: the span is
// separator-normalised by the caller (space/dash ->
// underscore); Latin plurals of a plural-allowed
// synonym canonicalise like the query trigger.
internal fun canonicalBookType(raw: String): String? {
    // Round 45 Area C: Locale.ROOT — a Turkish
    // default locale lowercased GUIDE to "guıde"
    // and the type never canonicalised.
    val folded = stripArabicDiacritics(
        raw.lowercase(Locale.ROOT)
    )
    for (entry in BOOK_TYPE_SYNONYMS) {
        val synonym = stripArabicDiacritics(
            entry.synonym.lowercase(Locale.ROOT)
        )
        if (folded == synonym) return entry.canonical
        if (entry.allowPlural &&
            (folded == synonym + "s" ||
                folded == synonym + "es")
        ) return entry.canonical
    }
    return null
}

class BookRepository(private val context: Context, private val localDb: AppDatabase) {

    // Fix 303: the only data source for search is Room now — no
    // Firestore read anywhere in this file.
    private val bookDao get() = localDb.localBookDao()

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
        // Fix 303: the local-data version is part of the key — a fresh
        // file never serves a result cached from the old file.
        query.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ") +
            "|v${LocalDataSync.currentDataVersion()}"

    companion object {
        // Round 11 Area C (P2-2): catalog audience values that
        // mean both boys and girls (see matchesFilters).
        internal val BOTH_AUDIENCES = setOf("students", "general")

        // Round 46 Area C: ONE stored-audience
        // canonicalisation for import and
        // matchesFilters. A both-audiences form
        // beside a gender (general/girls,
        // all/girls, students/girls, both/boys,
        // everyone/girls) is BOTH audiences —
        // gender-only matching stored/filtered it
        // girls-only and boys searches lost the
        // row. Bare all/everyone/everybody/both/
        // student(s) canonicalise to "students";
        // bare "general" stays "general" (the two
        // shipped both-forms keep their names).
        // Null = no recognised audience word; the
        // caller keeps its raw/span fallback.
        internal fun canonicalAudienceValue(
            raw: String
        ): String? {
            val folded = stripArabicDiacritics(
                raw.trim().lowercase(Locale.ROOT)
            )
            if (folded.isEmpty()) return null
            val tokens = folded
                .split(Regex("[^\\p{L}\\p{N}]+"))
                .filter { it.isNotEmpty() }
            val bothWords = setOf(
                "all", "everyone", "everybody",
                "both", "student", "students",
                "general",
                // Round 49 Area C: "mixed" beside
                // audience/gender (or a gender) is
                // both audiences, like "both".
                "mixed",
                // Round 50 Area C (F3): coed /
                // unisex name both audiences by
                // themselves, like "both" — a
                // content word beside them
                // ("unisex knowledge") still
                // stays raw via the filler rule.
                "coed", "unisex",
                // Round 51 Area C (F2): the
                // remaining natural both-forms —
                // coeducation / coeducational
                // (co-educational splits co +
                // educational, the filler below),
                // anyone / anybody like everyone.
                "coeducation", "coeducational",
                "anyone", "anybody",
                // Round 53 Area C (F2): dono /
                // donon / دونوں name both
                // audiences like "both" —
                // "dono ke liye" / دونوں کے لیے
                // read raw and filtered out
                // whole. A content word beside
                // them ("dono jild") still
                // stays raw via the filler rule.
                "dono", "donon", "دونوں",
                // Round 54 Area C (F2):
                // donoon / دونو spellings.
                "donoon", "دونو"
            )
            val hasBoth = tokens.any { it in bothWords }
            val boys = audienceWordsMatch(
                raw, BOYS_AUDIENCE_WORDS
            )
            val girls = audienceWordsMatch(
                raw, GIRLS_AUDIENCE_WORDS
            )
            // Round 47 Area C: natural both-forms
            // carry filler beside the both-word —
            // "both students only", "general
            // audience", "all students", "everyone
            // welcome" read raw and filtered out
            // whole (all students canonicalised
            // here but never fetched, see the DAO
            // token clause). Filler is a closed
            // list: a content word beside the
            // both-word ("students and teachers",
            // "general knowledge") stays
            // unrecognised, never both-audiences
            // by accident.
            val fillerWords = setOf(
                "only", "audience", "welcome", "are",
                "is", "for", "to", "open", "public",
                "gender", "genders", "the", "a", "an",
                "of", "them",
                // Round 48 Area C: natural quantifier
                // / conjunction forms beside the
                // both-word — "both students and
                // general", "every/each/any student",
                // "sab/tamam students" read raw and
                // filtered out whole. A content word
                // still keeps the form unrecognised
                // ("general knowledge and students").
                "and", "every", "each", "any",
                "sab", "tamam",
                // Round 49 Area C: Roman/Urdu
                // postposition filler — "both ke
                // liye" / "sab ke liye" / سب کے لیے
                // read raw and filtered out whole.
                "ke", "liye", "کے", "لیے",
                "سب", "تمام",
                // Round 50 Area C (F3): natural
                // both-form filler — "mixed
                // class", "co-ed" (co + ed),
                // "gender neutral", "har kisi
                // ke liye" / ہر کسی کے لیے,
                // "aam audience" / عام audience
                // read raw and dropped from both
                // darja lists. A content word
                // ("general knowledge") is still
                // no filler and stays raw.
                "class", "co", "ed", "neutral",
                "har", "kisi", "aam",
                "ہر", "کسی", "عام",
                // Round 51 Area C (F2): filler
                // for co-educational, mixed-sex /
                // both sexes, either gender,
                // sabhi/sab logon ke liye. A
                // content word ("general
                // knowledge", "har teacher")
                // is still no filler.
                "educational", "sex", "sexes",
                "either", "sabhi", "logon", "log",
                "people",
                // Round 52 Area C (F2): filler for
                // co-education, sab/sabhi/tamam
                // log, سب لوگ, ہر کوئی / har koi.
                // A content word ("general
                // knowledge", "har teacher",
                // "sab teacher") is still no
                // filler and stays raw.
                "education", "koi",
                "لوگ", "کوای"
            )
            // Round 49 Area C: natural both-forms
            // with NO both-word — a quantifier
            // over gender/audience or ke liye
            // ("every gender", "any gender",
            // "sab ke liye", سب کے لیے), and
            // public/open audience ("public
            // audience", "open audience") — read
            // raw and filtered out whole. The
            // quantifier alone is NOT a both-word
            // ("every girl" stays girls, "any
            // teacher" stays raw): every token
            // must still be filler/both, and a
            // content word keeps the form raw.
            val quantifiers = setOf(
                "every", "each", "any", "sab",
                "tamam", "سب", "تمام",
                // Round 50 Area C (F3): har/aam
                // (ہر/عام) quantify like sab —
                // "har kisi ke liye", "aam
                // audience" are both audiences;
                // "har teacher" stays raw.
                "har", "aam", "ہر", "عام",
                // Round 51 Area C (F2): sabhi
                // and either quantify like sab /
                // any — "sabhi ke liye",
                // "either gender" are both
                // audiences; "either teacher"
                // stays raw (content word).
                "sabhi", "either"
            )
            val naturalBoth =
                tokens.all {
                    it in bothWords ||
                        it in fillerWords
                } && (
                    (tokens.any { it in quantifiers } &&
                        tokens.any {
                            it in setOf(
                                "gender", "genders",
                                "audience", "ke",
                                "liye", "کے", "لیے",
                                // Round 52 Area C
                                // (F2): either/any/
                                // every sex, and a
                                // quantifier over
                                // people — sab/
                                // sabhi/tamam log,
                                // سب لوگ, ہر کوئی /
                                // har koi — are both
                                // audiences. The
                                // quantifier is
                                // still required:
                                // bare log/sex names
                                // nothing, and a
                                // content word
                                // ("sab teacher")
                                // keeps the form raw
                                // via the filler rule.
                                "sex", "sexes",
                                "log", "logon",
                                "people", "koi",
                                "لوگ", "کوای"
                            )
                        }) ||
                        (tokens.any {
                            it == "public" ||
                                it == "open"
                        } && tokens.any {
                            it in setOf(
                                "audience", "gender",
                                "genders",
                                // Round 51 Area C
                                // (F2): "public ke
                                // liye" is both
                                // audiences like
                                // "public audience".
                                "ke", "liye"
                            )
                        }) ||
                        // Round 50 Area C (F3):
                        // "co-ed" / "co ed" and
                        // "gender neutral" name
                        // both audiences with no
                        // both-word.
                        // Round 51 Area C (F2):
                        // "co-educational" likewise.
                        (tokens.any { it == "co" } &&
                            tokens.any {
                                it == "ed" ||
                                    it == "educational" ||
                                    // Round 52 Area C
                                    // (F2): co-education
                                    // beside co-ed /
                                    // co-educational.
                                    it == "education"
                            }) ||
                        (tokens.any {
                            it == "gender" ||
                                it == "genders"
                        } && tokens.any {
                            it == "neutral"
                        })
                    )
            return when {
                hasBoth && (boys || girls) ->
                    "students"
                boys && girls -> "students"
                boys -> "boys"
                girls -> "girls"
                (hasBoth || naturalBoth) &&
                    tokens.all {
                        it in bothWords ||
                            it in fillerWords
                    } ->
                    if (tokens.none {
                            it in bothWords &&
                                it != "general"
                        }
                    ) {
                        "general"
                    } else {
                        "students"
                    }
                else -> null
            }
        }

        // Round 42 Area C (F7/F8): ONE quantifier
        // table and ONE volume-noun table for
        // stopwords, fetch want-words, nameWordCount
        // and set detection. Decision: dono/both =
        // the first TWO volumes (a pair request),
        // har/each/every = the whole set.
        internal val SET_QUANTIFIERS = setOf(
            "tamam", "saari", "sari", "kul", "poori",
            "puri", "poora", "pura", "poore", "sara",
            "saara", "saray", "har", "dono", "both",
            "each", "every", "all", "sab", "sabhi",
            "mukammal", "complete",
            "تمام", "ساری", "پوری", "پورا", "پورے",
            "سارا", "سارے", "ہر", "دونوں", "سب",
            "کل", "مکمل"
        ).map { stripArabicDiacritics(it) }.toSet()
        internal val VOLUME_NOUNS = setOf(
            "jild", "jilden", "jildain", "jildon",
            "jildoun", "volume", "volumes", "vol",
            "vols", "hissa", "hissay", "hissain",
            "hisse", "hisson", "hissoun", "part",
            "parts", "set", "sets",
            "جلد", "جلدیں", "جلدوں", "حصہ", "حصے",
            "حصوں", "سیٹ", "المجلد", "مجلد", "الجز",
            "جز"
        ).map { stripArabicDiacritics(it) }.toSet()
        // Round 42 Area C (F1/F11): ONE audience
        // synonym table — parse, filter fallback
        // and the audience-scoped DAO fetch all read
        // it, so a synonym the query accepts is a
        // synonym the fetch can reach.
        internal val BOYS_AUDIENCE_WORDS = listOf(
            "boys", "boy", "male", "لڑکوں", "لڑکے",
            "لڑکا", "طلبہ", "طلبا", "طالب", "بنین",
            // Round 45 Area C: طالبعلم / طالب العلم
            // (student) is boys, consistently —
            // query, import and filter fallback all
            // read this table.
            "طالبعلم", "طالب العلم",
            "بوائز", "talaba", "talba", "ladke",
            "larkay", "larka", "ladka",
            // Round 51 Area C (F2): oblique
            // plurals, symmetric with the
            // girls forms below.
            "ladkon", "larkon",
            // Round 52 Area C (F2): males plural
            // (the word boundary blocks male
            // inside it) and Roman talib beside
            // طالب/talaba. men/women deliberately
            // NOT added — owner decision pending
            // (adult audience naming).
            "males", "talib",
            // Round 53 Area C (F2): Roman
            // baneen beside بنین, and the
            // short oblique ladko/larko
            // beside ladkon/larkon — a
            // "ladko ke liye" query parsed
            // no audience.
            "baneen", "banin", "ladko", "larko",
            // Round 54 Area C (F2): larke
            // (beside ladke/larkay) and
            // talibeen (طالبین Roman).
            "larke", "talibeen", "talibin",
            // Round 55 Area C (F5): talibain
            // beside talibeen/talibin. Roman
            // khawateen deliberately NOT
            // added — adult-audience naming
            // is an owner decision pending,
            // like men/women above.
            "talibain",
            // Round 56 Area C (F5):
            // taalibain / taalibeen long-vowel
            // spellings. Roman khawateen stays
            // OUT — owner decision pending.
            "taalibain", "taalibeen",
            // Round 57 Area C (F5):
            // taalibin / talabah / tulaba.
            "taalibin", "talabah", "tulaba",
            // Round 58 Area C (F10):
            // taalibaan / taalibon /
            // talibon / tulabaa are boys.
            // Roman khawateen / men / women
            // stay OUT — owner decision.
            "taalibaan", "taalibon",
            "talibon", "tulabaa",
            // Round 59 Area C (F10):
            // talibaan / talibaon are
            // boys. Roman khawateen /
            // men / women stay OUT.
            "talibaan", "talibaon",
            // Round 60 Area C (F10):
            // طالبوں / طلباء / tulbaa /
            // taalba / talbaan / ladkay /
            // larkey are boys. Roman
            // khawateen / men / women stay
            // OUT — owner decision.
            "طالبوں", "طلباء", "tulbaa",
            "taalba", "talbaan", "ladkay",
            "larkey",
            // Round 61 Area C (F10):
            // بچے / بچوں / bachay /
            // bachche are boys. Roman
            // khawateen / men / women
            // stay OUT — owner decision.
            "بچے", "بچوں", "bachay",
            "bachche",
            // Round 62 Area C (F10):
            // bachon / bache / bachcha
            // are boys. Roman
            // khawateen / men / women
            // stay OUT — owner
            // decision.
            "bachon", "bache", "bachcha",
            // Round 63 Area C (F10):
            // bachcho are boys. Roman
            // khawateen / men / women
            // stay OUT — owner
            // decision.
            "bachcho",
            // Round 64 Area C (F9):
            // bacha / bachchay are
            // boys. Roman khawateen /
            // men / women stay OUT —
            // owner decision.
            "bacha", "bachchay"
        )
        internal val GIRLS_AUDIENCE_WORDS = listOf(
            "girls", "girl", "female", "لڑکیوں",
            "لڑکیاں", "لڑکی", "طالبات", "طالبہ",
            "بنات", "خواتین", "گرلز", "talibat",
            "talibaat", "ladki", "larkiyan", "larki",
            // Round 51 Area C (F2): ladkiyan was
            // missing (only ladki/larkiyan/
            // larki, and the word boundary
            // blocks ladki inside it), so
            // "ladke aur ladkiyan" read
            // boys-only. Oblique plurals too.
            "ladkiyan", "ladkiyon", "larkiyon",
            // Round 52 Area C (F2): females
            // plural and Roman taliba beside
            // طالبہ/talibat (boundary keeps
            // talib out of taliba).
            "females", "taliba",
            // Round 53 Area C (F2): Roman
            // banat beside بنات, and the
            // short oblique ladkiyo/larkiyo
            // beside ladkiyon/larkiyon.
            "banat", "ladkiyo", "larkiyo",
            // Round 54 Area C (F2): banaat
            // and ladkiyaan/larkiyaan.
            "banaat", "ladkiyaan", "larkiyaan",
            // Round 56 Area C (F5): talbaat /
            // taalibaat beside talibaat.
            "talbaat", "taalibaat",
            // Round 57 Area C (F5):
            // taaliba / talibah. Roman
            // khawateen stays OUT — owner
            // decision pending.
            "taaliba", "talibah",
            // Round 58 Area C (F10):
            // taalibat / talibatein are
            // girls.
            "taalibat", "talibatein",
            // Round 59 Area C (F10):
            // taalibatein / banatein are
            // girls.
            "taalibatein", "banatein",
            // Round 60 Area C (F10):
            // طالباتوں / بناتوں /
            // talibaton / taalibaton /
            // banaton / banaaton / بچیاں /
            // بچیوں are girls.
            "طالباتوں", "بناتوں",
            "talibaton", "taalibaton",
            "banaton", "banaaton",
            "بچیاں", "بچیوں",
            // Round 61 Area C (F10):
            // bachiyan are girls.
            "bachiyan",
            // Round 62 Area C (F10):
            // bachion are girls.
            "bachion",
            // Round 63 Area C (F10):
            // bachchi / bachchiyan /
            // bachchion / bachiyaan /
            // larkion / ladkion are
            // girls.
            "bachchi", "bachchiyan",
            "bachchion", "bachiyaan",
            "larkion", "ladkion",
            // Round 64 Area C (F9):
            // bachi / bachchiyaan /
            // banaatein are girls.
            "bachi", "bachchiyaan",
            "banaatein"
        )

        // Round 43 Area C: audience words match
        // LONGEST-first, never bare substring.
        // طالب substring-matches طالبہ/طالبات, so
        // a girls query/book read boys && girls and
        // the audience filter vanished whole (21
        // shipped rows carry طالبات keywords).
        // An occurrence contained in a LONGER
        // audience word (either gender) never
        // counts for the shorter word; a glued
        // prefix counts only for the Arabic
        // article/preposition forms shipped
        // keywords carry (للطالبین, الطالبات),
        // never مطالبہ. Audit of the rest of the
        // table: لڑکا/لڑکی share no substring,
        // لڑکی inside لڑکیوں is same-gender, and
        // boy/boys + male/female are Latin, where
        // containsWordTrigger's letter boundary
        // already refuses the shorter form.
        internal fun audienceWordsMatch(
            text: String,
            words: List<String>
        ): Boolean {
            val folded = stripArabicDiacritics(
                text.lowercase(Locale.ROOT)
            )
            val allWords = (
                BOYS_AUDIENCE_WORDS +
                    GIRLS_AUDIENCE_WORDS
                ).map {
                    stripArabicDiacritics(it.lowercase(Locale.ROOT))
                }.filter { w -> w.any { it.code > 127 } }
            fun occurrences(
                needle: String
            ): List<IntRange> {
                val out = mutableListOf<IntRange>()
                var from = 0
                while (true) {
                    val at = folded.indexOf(needle, from)
                    if (at < 0) break
                    out.add(at until at + needle.length)
                    from = at + 1
                }
                return out
            }
            val longerSpans = allWords.flatMap {
                occurrences(it)
            }
            return words.any { rawWord ->
                val word = stripArabicDiacritics(
                    rawWord.lowercase(Locale.ROOT)
                )
                if (word.all { it.code <= 127 }) {
                    containsWordTrigger(text, rawWord)
                } else {
                    occurrences(word).any { span ->
                        val contained = longerSpans.any {
                            it.first <= span.first &&
                                it.last >= span.last &&
                                (it.last - it.first) >
                                (span.last - span.first)
                        }
                        if (contained) {
                            false
                        } else {
                            var segStart = span.first
                            while (segStart > 0 &&
                                (folded[segStart - 1]
                                    .isLetterOrDigit())
                            ) {
                                segStart--
                            }
                            var segEnd = span.last + 1
                            while (segEnd < folded.length &&
                                folded[segEnd]
                                    .isLetterOrDigit()
                            ) {
                                segEnd++
                            }
                            val prefix = folded.substring(
                                segStart, span.first
                            )
                            val suffix = folded.substring(
                                span.last + 1, segEnd
                            )
                            // Round 44 Area C (F2): the
                            // glued-prefix allowlist
                            // missed real forms — the
                            // shipped شرح
                            // العربیۃالطالبین row
                            // (prefix العربیۃال) never
                            // reached the boys fallback,
                            // and وللطالبات /
                            // فللطالبات / کالطالبات
                            // queries parsed no
                            // audience.
                            // Round 45 Area C: any long
                            // prefix merely ENDING in ال
                            // was too loose — مثالطالبات
                            // (prefix مثال) read girls
                            // and حلالطالب (prefix حلال)
                            // read boys, though مثال /
                            // حلال are whole words whose
                            // final ال is no article. A
                            // long glued prefix now counts
                            // only in the shipped shape:
                            // a ة/ۃ-final word (folded ہ)
                            // carrying the article /
                            // contraction (العربیہال,
                            // مدرسہال), beside the short
                            // article/conjunction forms.
                            // مطالبہ (prefix م) still
                            // never counts. The suffix is
                            // judged too: inflection
                            // (طالبین/طالبون) and glued
                            // postpositions count, a
                            // different lexeme does not
                            // (طالبان is not boys).
                            val prefixOk =
                                prefix.isEmpty() ||
                                    prefix in setOf(
                                        "ال", "لل", "ل",
                                        "و", "بال", "وال",
                                        "فال"
                                    ) ||
                                    (prefix.length <= 3 &&
                                        prefix.all {
                                            it in "وفبکل"
                                        }) ||
                                    (prefix.length <= 3 &&
                                        (prefix.endsWith("ال") ||
                                            prefix.endsWith("لل"))) ||
                                    prefix.endsWith("ہال") ||
                                    prefix.endsWith("ہلل")
                            val suffixOk = suffix in setOf(
                                "", "ین", "ون", "وں",
                                "کی", "کے", "کا", "کو",
                                "میں", "سے", "پر", "نے",
                                "تک", "بھی", "والی",
                                "والے", "والا"
                            )
                            prefixOk && suffixOk
                        }
                    }
                }
            }
        }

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
            // Round 31 Area C (P3-2): same filler as
            // QaRepository EXCEPT "will" — census: it is
            // content in one book ("madani will" =
            // wasiyat-nama), so a book search keeps it.
            "in", "on", "for", "to", "and", "or", "with", "from", "by", "at",
            "this", "that", "you", "not",
            "par", "per", "wala", "karna", "hota", "batao",
            // Round 53 Area C (F2): Roman liye
            // beside لیے — "dono ke liye kitab"
            // kept liye as a name token.
            "liye",
            "کیا", "ہے", "ہیں", "کا", "کی", "کے", "کو", "سے", "میں", "اور", "یا",
            "یہ", "وہ", "تو", "بھی", "نہیں", "مجھے", "میرا", "میری", "کچھ",
            "کون", "کونسا", "کیسا", "کتنا",
            "پر", "ہو", "لیے", "والا", "بعد", "کرنا",
            "pdf", "book", "books", "kitab", "kitaab", "download", "chahiye",
            "de", "do", "link", "لنک", "کتاب", "ڈاؤن", "لوڈ",
            // Fix 270: set words describe the WANT (all volumes / first
            // N volumes), not the book — dropped before the query; the
            // set itself is detected separately (isSetRequest below).
            "tamam", "saari", "sari", "kul", "poori", "puri", "jild",
            "jilden", "jildain", "pehli", "first", "volumes", "volume",
            // Round 38 Area C (NEW-5): the set synonyms
            // describe the WANT like tamam does — left
            // in, "sab"/"mukammal"/"complete"/"set"
            // rode into the fetch as name tokens and
            // poisoned the AND stage.
            "sab", "sabhi", "mukammal", "complete", "set",
            // Round 39 Area C (F7): the plural set noun
            // describes the WANT like the singular —
            // "bahar 3 sets" kept "sets" as a name token.
            "sets",
            // Round 33 Area C (P3-3): hissa/part set words
            // describe the WANT like jild does — "tamam
            // hissay" kept hissay as a name token and the
            // set never formed.
            // Round 34 Area C (F2): the Roman oblique
            // plurals too — "tamam hisse" / "tamam
            // jildon" kept hisse/jildon as name tokens
            // (jldn fetched nothing) and no set formed.
            "hissa", "hissay", "hissain", "part", "parts",
            "hisse", "jildon", "jildoun", "hisson", "hissoun",
            // Round 35 Area C (F2): جلدوں, the Urdu oblique
            // plural — Roman jildon joined in Round 34 but
            // جلدوں still survived as a name token and
            // poisoned the fetch (حصوں was already here).
            "تمام", "ساری", "پہلی", "جلد", "جلدیں", "جلدوں",
            // Round 42 Area C (F7/F8): quantifier
            // family + vol/vols describe the WANT.
            "poora", "pura", "poore", "sara", "saara",
            "saray", "har", "dono", "donon", "both", "each",
            "every", "vol", "vols",
            "پورا", "پورے", "سارا", "سارے", "ہر",
            "دونوں",
            // Round 38 Area C (NEW-5): Urdu set synonyms
            // (سب/کل/مکمل + سیٹ), same want-word rule.
            "سب", "کل", "مکمل", "سیٹ",
            "حصہ", "حصے", "حصوں",
            // Round 36 Area C (C3): the Arabic volume
            // words (المجلد x10 titles, الجزء x14) join
            // جلد here — a variant token (مجلد vs the
            // stored المجلد, جز vs الجز) survived as a
            // name token and poisoned the AND-fetch.
            // Raw + folded forms (الجزء -> الجز,
            // جزء -> جز under the shared fold).
            "المجلد", "مجلد", "الجزء", "جزء", "الجز", "جز"
        // Round 24 Area C (P2): folded form, like the tokens
        // judged against this set (كتاب -> کتاب is dropped).
        ).map { stripArabicDiacritics(it) }.toSet()

        // Round 39 Area C (F8): the set want-words.
        // They are stopwords only beside real content:
        // مکمل is in 71 shipped titles and the exact
        // phrase query "مکمل سیٹ" (عربی کا معلم چار حصے
        // مکمل سیٹ) tokenized to NOTHING and answered
        // "not available" — the want-words were the
        // whole query. tokenize keeps them as fetch
        // tokens when no content token remains; beside
        // a book name they still drop (the set itself
        // is detected by isSetRequest). Roman twins
        // sab/sabhi/mukammal/complete/set(s) alike.
        private val SET_WANT_WORDS = setOf(
            "sab", "sabhi", "mukammal", "complete",
            "set", "sets", "سب", "کل", "مکمل", "سیٹ"
        ).map { stripArabicDiacritics(it) }.toSet()

        // Round 40 Area C (NEW4): every set want-word
        // (quantifier + volume/set noun), for the
        // fetch when want-words are all the query
        // carries beside a set/volume count digit.
        private val SET_FETCH_WANT_WORDS = SET_WANT_WORDS +
            setOf(
                // Round 41 Area C (NEW3): "kul" — the
                // one STOPWORDS quantifier missing
                // here (tamam/saari/sari/poori/puri/
                // sab/sabhi/mukammal/complete and
                // تمام/ساری/پوری/سب/کل/مکمل audited
                // present): "kul 5 jilden" fetched on
                // [jilden] alone, the quantifier the
                // user typed never reached the fetch.
                "tamam", "saari", "sari", "kul",
                "poori", "puri", "poora", "pura",
                "poore", "sara", "saara", "saray",
                "har", "dono", "both", "each", "every",
                "پورا", "پورے", "سارا", "سارے", "ہر",
                "دونوں", "vol", "vols",
                "all", "pehli", "first",
                "تمام", "ساری", "پوری", "پہلی",
                "jild", "jilden", "jildain", "jildon",
                "jildoun", "volume", "volumes",
                "hissa", "hissay", "hissain", "hisse",
                "hisson", "hissoun", "part", "parts",
                "جلد", "جلدیں", "جلدوں",
                "حصہ", "حصے", "حصوں",
                "المجلد", "مجلد", "الجز", "جز"
            ).map { stripArabicDiacritics(it) }.toSet()

        // Round 42 Area C (F19): exact titles past 10
        // content tokens truncated mid-title.
        private const val MAX_QUERY_TOKENS = 16
        private const val MAX_RESULTS = 10
        // Fix 288: in-memory search cache — last 20 queries, 10-min TTL.
        private const val SEARCH_CACHE_MAX_ENTRIES = 20
        private const val SEARCH_CACHE_TTL_MILLIS = 10 * 60 * 1000L
        // Fix 270: a set request ("tamam jilden") needs every volume of
        // the book, not just the top 10 — the Firestore limit is raised
        // for set requests only.
        private const val MAX_SET_RESULTS = 30
        // Round 48 Area C: the audience-darja
        // fetch bound. The DAO fetch is broader
        // than the exact audience judge (see
        // buildAudienceDarjaQuery), so its LIMIT
        // must leave room for the false forms
        // (general knowledge / student union /
        // both volumes) the exact filter then
        // drops: at the old LIMIT 30, thirty
        // newest false forms filled the fetch
        // whole and a genuine older row never
        // reached matchesFilters. 1,000 covers
        // the largest shipped darja (362 rows)
        // whole with headroom; the caller
        // filters first and only then limits to
        // MAX_SET_RESULTS genuine rows.
        // Round 49 Area C: raised 1,000 ->
        // 5,000, judged safe — the fetch is
        // darja-scoped, so shipped data (largest
        // darja 362) never pays for the raise;
        // only a darja that actually carries
        // thousands of sequence-matching rows
        // materialises them, conversion still
        // stops at MAX_SET_RESULTS genuine
        // rows, and a genuine row behind up to
        // 4,999 newest false forms now reaches
        // the exact judge. Past 5,000 false
        // forms in one darja remains the
        // accepted residual.
        internal const val AUDIENCE_DARJA_FETCH_LIMIT =
            5_000
        // Round 38 Area C (NEW-5): first-N number words
        // (see firstNumberWordCount) — the shared
        // 1..10 table plus 11..20 in Roman/English/Urdu.
        private val FIRST_N_NUMBER_WORDS: Map<String, Int> =
            SEARCH_NUMBER_WORDS.mapValues { it.value.toInt() } +
                mapOf(
                    "eleven" to 11, "gyarah" to 11, "گیارہ" to 11,
                    "twelve" to 12, "barah" to 12, "بارہ" to 12,
                    "thirteen" to 13, "terah" to 13, "تیرہ" to 13,
                    "fourteen" to 14, "chaudah" to 14, "چودہ" to 14,
                    "fifteen" to 15, "pandrah" to 15, "پندرہ" to 15,
                    "sixteen" to 16, "solah" to 16, "سولہ" to 16,
                    "seventeen" to 17, "satrah" to 17, "سترہ" to 17,
                    "eighteen" to 18, "atharah" to 18, "اٹھارہ" to 18,
                    "nineteen" to 19, "unnees" to 19, "انیس" to 19,
                    "twenty" to 20, "bees" to 20, "بیس" to 20
                ).mapKeys { stripArabicDiacritics(it.key) }
        // Fix 294: a topic tap ("all Seerat books") needs the whole
        // topic, not just the top 10 — the topic query raises the
        // Firestore limit the same way a set request does.
        private const val MAX_TOPIC_RESULTS = 30

        // Fix 295 (smart filters): darja words -> the canonical Urdu
        // stage label stored in `darja` (and already in `yearUr` on
        // ~2,288 Drive docs). The ordinal -> stage table is the seeded
        // data's own mapping (year <-> yearUr in qa-books-seed.json):
        // 1st = عامہ اول, 2nd = عامہ دوم, 3rd = خاصہ اول,
        // 4th = خاصہ دوم, 5th = عالیہ اول, 6th = عالیہ دوم,
        // 7th = عالمیہ اول, 8th = عالمیہ دوم.
        // Two tiers: ALWAYS triggers (a full phrase — stage label,
        // "darja X", "saal X", "X year" — or a bare ordinal that can
        // never be anything else), and CONTEXT triggers (bare ordinals
        // that are ALSO people's names — "saniya", "rabia", "samina" —
        // which fire only when "darja"/"سال"/"year" is in the query too,
        // so "Rabia Basri ki kitab" never becomes a darja-4 filter).
        // Deliberately NOT triggers: bare "اول"/"دوم" ("awwal"/"doum")
        // — ambiguous across stages; bare "سوم"/"چہارم"/... — "جلد
        // سوم" is a VOLUME (3rd volume), not a darja; only "سال سوم"
        // (with سال) means the 3rd year. The darja ordinals
        // (اولیٰ/ثانیہ/ثالثہ/...) never denote a volume, so bare use
        // of the safe ones is fine.
        // Round 39 Area C (F1): the SHIPPED non-standard
        // stages (starter-v12 census, exact stored label
        // text). تخصص فی الحدیث (5) / التفسیر (4) /
        // العلوم العربیۃ (3) / التوقیت (3) / الفقہ
        // والاقتصاد الاسلامی (3) / الاقتصاد الاسلامی (1) /
        // الاقتصادیات (1) beside الفقہ (12); متوسطہ سال
        // اول (17) / دوم (18); دورۃ التجوید والقراۃ سال
        // اول / دوم (3+3, +1 bare); ابتدائیہ (20),
        // کلیۃ الشریعہ (6), دورہ حدیث (2). None of these
        // is عامہ/تخصص فی الفقہ, yet the bare تخصص and
        // سال اول/دوم triggers below claimed every one
        // of them. These phrases are judged FIRST (see
        // parseDarja), longest تخصص phrase first so
        // الفقہ والاقتصاد الاسلامی never reads as plain
        // الفقہ. Roman forms are the shipped keywords'
        // own spellings (takhassus fil hadith,
        // mutawassita, ibtidaiya/ibtedaiya,
        // kulliyatush shariah, dawra hadith, dora
        // tajweed). The bare دورۃ التجوید والقراۃ label
        // (1 row) is canonical stored text but carries
        // no query trigger: a bare query names the whole
        // course, not that one row.
        private val DARJA_SPECIFIC_TRIGGERS: List<Pair<String, List<String>>> = listOf(
            "تخصص فی الفقہ والاقتصاد الاسلامی" to listOf(
                "تخصص فی الفقہ والاقتصاد الاسلامی",
                "تخصص فی الفقه والاقتصاد الاسلامی",
                "takhassus fil fiqh wal iqtisad",
                "specialization in fiqh and islamic economics"
            ),
            "تخصص فی الحدیث" to listOf(
                "تخصص فی الحدیث", "takhassus fil hadith",
                "takhassus fil hadeeth",
                "specialization in hadith",
                "specialisation in hadith"
            ),
            "تخصص فی التفسیر" to listOf(
                "تخصص فی التفسیر", "takhassus fit tafseer",
                "takhassus fil tafseer",
                "specialization in tafseer",
                "specialization in tafsir"
            ),
            "تخصص فی العلوم العربیۃ" to listOf(
                "تخصص فی العلوم العربیۃ",
                "تخصص فی العلوم العربیه",
                "takhassus fil uloom ul arabiya",
                "takhassus fil uloom il arabia",
                "specialization in arabic sciences"
            ),
            "تخصص فی التوقیت" to listOf(
                "تخصص فی التوقیت", "takhassus fit tauqeet",
                "takhassus fil tauqeet",
                "specialization in tauqeet"
            ),
            "تخصص فی الاقتصاد الاسلامی" to listOf(
                "تخصص فی الاقتصاد الاسلامی",
                "takhassus fil iqtisad",
                "specialization in islamic economics",
                "specialization in islamic economy"
            ),
            "تخصص فی الاقتصادیات" to listOf(
                "تخصص فی الاقتصادیات",
                "takhassus fil iqtisadiyat",
                "specialization in economics"
            ),
            "تخصص فی الفقہ" to listOf(
                "تخصص فی الفقہ", "تخصص فی الفقه",
                "takhassus fil fiqh",
                "specialization in fiqh",
                "specialisation in fiqh"
            ),
            "متوسطہ سال اول" to listOf(
                "متوسطہ سال اول", "متوسطہ اول",
                "mutawassita awwal", "mutawassita awal",
                "mutawassita first"
            ),
            "متوسطہ سال دوم" to listOf(
                "متوسطہ سال دوم", "متوسطہ دوم",
                "mutawassita doum", "mutawassita dom",
                "mutawassita second"
            ),
            "دورۃ التجوید والقراۃ سال اول" to listOf(
                "دورۃ التجوید والقراۃ سال اول",
                "دورۃ التجوید سال اول",
                "تجوید سال اول",
                "dora tajweed first", "dora tajweed 1",
                "tajweed first year"
            ),
            "دورۃ التجوید والقراۃ سال دوم" to listOf(
                "دورۃ التجوید والقراۃ سال دوم",
                "دورۃ التجوید سال دوم",
                "تجوید سال دوم",
                "dora tajweed second", "dora tajweed 2",
                "tajweed second year"
            ),
            "ابتدائیہ" to listOf(
                "ابتدائیہ", "ibtidaiya", "ibtedaiya",
                "ibtidaia"
            ),
            "کلیۃ الشریعہ" to listOf(
                "کلیۃ الشریعہ", "کلیة الشريعة",
                "kulliyatush shariah",
                "kulliyat us shariah",
                "kulyatush shariah"
            ),
            "دورہ حدیث" to listOf(
                "دورہ حدیث", "دورۃ الحدیث",
                "dawra hadith", "dora hadith",
                "daura hadith"
            )
        )
        // Round 40 Area C (NEW1): shipped SYNONYM
        // phrases for canonical stages (starter-v12
        // census, exact stored yearUr / keyword text):
        // عالمیہ ثانیہ (18 yearUr rows) is عالمیہ دوم,
        // خاصہ ثانیہ (13) is خاصہ دوم, عالمیہ اولٰی
        // (10) is عالمیہ اول — the bare اولیٰ trigger
        // below claimed it for عامہ اول. Roman keyword
        // spellings: aamma doam (19), aaliya doam
        // (19), khasa doam (14), aamma awwal (15).
        // Judged FIRST in parseDarja, before every
        // generic trigger, so a synonym phrase can
        // never be claimed by a bare ordinal inside it.
        private val DARJA_SYNONYM_TRIGGERS:
            List<Pair<String, List<String>>> = listOf(
                "عالمیہ دوم" to listOf("عالمیہ ثانیہ"),
                "خاصہ دوم" to listOf("خاصہ ثانیہ", "khasa doam"),
                "عالمیہ اول" to listOf("عالمیہ اولٰی", "عالمیہ اولی"),
                "عامہ دوم" to listOf("aamma doam", "aama doam"),
                "عالیہ دوم" to listOf("aaliya doam"),
                "عالمیہ دوم" to listOf("aalmiya doam"),
                "عامہ اول" to listOf("aamma awwal"),
                // Awwal twins audited (F10): khasa/
                // aaliya/aalmiya awwal already trigger
                // in DARJA_ALWAYS_TRIGGERS below.
                "عالیہ اول" to listOf("aaliya awwal"),
                "عالمیہ اول" to listOf("aalmiya awwal")
            )
        private val DARJA_ALWAYS_TRIGGERS: List<Pair<String, List<String>>> = listOf(
            // Fix 298: the colloquial ordinal forms ("پہلے سال",
            // "تیسرے سال" ...) were all missing — only "سال اول/دوم/..."
            // triggered, so "پہلے سال کی کتابیں" parsed no darja and
            // degraded to an unfiltered search. All 8 forms, both
            // genders (پہلے/پہلا ... آٹھویں/آٹھواں).
            "عامہ اول" to listOf("عامہ اول", "aama awwal", "aama awal", "درجہ اولیٰ", "درجہ اولی", "اولیٰ", "ula", "سال اول", "پہلے سال", "پہلا سال",
                // Round 53 Area C (F11): Roman saal
                // forms beside the Urdu ones —
                // "pehla saal" / "saal awwal"
                // parsed no darja while پہلا سال /
                // سال اول did.
                "pehla saal", "pehle saal",
                "saal awwal", "saal awal",
                // Round 58 Area C (F9):
                // reversed awwal saal.
                "awwal saal", "awal saal",
                // Round 54 Area C (F10):
                // feminine pehli saal / پہلی سال.
                "pehli saal", "پہلی سال",
                // Round 59 Area C (F9).
                "pehlay saal",
                // Round 60 Area C (F9):
                // pehla darja names the year
                // like pehla saal.
                "pehla darja", "pehle darja",
                "pehli darja", "pehlay darja",
                // Round 64 Area C (F8):
                // پہلا / پہلے / پہلی درجہ.
                "پہلا درجہ", "پہلے درجہ",
                "پہلی درجہ"),
            "عامہ دوم" to listOf("عامہ دوم", "aama doum", "aama dom", "درجہ ثانیہ", "سال دوم", "دوسرے سال", "دوسرا سال",
                "dusra saal", "dusre saal",
                "doosra saal", "doosre saal",
                "saal doum", "saal dom", "saal doam",
                "dusri saal", "doosri saal",
                "دوسری سال",
                // Round 58 Area C (F9):
                // reversed doum saal.
                "doum saal", "dom saal",
                // Round 59 Area C (F9).
                "doosray saal",
                // Round 60 Area C (F9).
                "dusra darja", "dusre darja",
                "doosra darja",
                "doosray darja", "dusri darja",
                "doosri darja",
                // Round 64 Area C (F8):
                // doosre darja, دوسرا /
                // دوسرے / دوسری درجہ.
                "doosre darja",
                "دوسرا درجہ", "دوسرے درجہ",
                "دوسری درجہ"),
            "خاصہ اول" to listOf("خاصہ اول", "khasa awwal", "khasa awal", "درجہ ثالثہ", "ثالثہ", "salisa", "سال سوم", "تیسرے سال", "تیسرا سال", "teesre saal", "teesra saal",
                "saal soum", "saal soom",
                "teesri saal", "تیسری سال",
                // Round 57 Area C (F10): tisra.
                "tisra saal", "tisre saal",
                // Round 58 Area C (F9):
                // tisri saal, reversed
                // soum saal.
                "tisri saal", "soum saal",
                "soom saal",
                // Round 59 Area C (F9).
                "teesray saal",
                // Round 60 Area C (F9):
                // teesra / teesri darja.
                "teesra darja", "teesre darja",
                "teesray darja",
                "teesri darja", "tisra darja",
                "tisri darja",
                // Round 64 Area C (F8):
                // tisre darja, تیسرا /
                // تیسرے / تیسری درجہ.
                "tisre darja",
                "تیسرا درجہ", "تیسرے درجہ",
                "تیسری درجہ"),
            "خاصہ دوم" to listOf("خاصہ دوم", "khasa doum", "khasa dom", "درجہ رابعہ", "سال چہارم", "چوتھے سال", "چوتھا سال",
                "chautha saal", "chauthe saal",
                "saal chaharam", "saal chaharum",
                "chauthi saal", "چوتھی سال",
                // Round 57 Area C (F10): chotha.
                "chotha saal", "chothe saal",
                // Round 58 Area C (F9):
                // chothi saal.
                "chothi saal",
                // Round 59 Area C (F9).
                "chauthay saal",
                // Round 61 Area C (F9):
                // chautha darja / چوتھا درجہ
                // name the year like
                // chautha saal.
                "chautha darja",
                "chauthe darja",
                "chauthi darja",
                "chauthay darja",
                // Round 62 Area C (F9):
                // chotha darja.
                "chotha darja",
                "چوتھا درجہ", "چوتھے درجہ",
                "چوتھی درجہ",
                // Round 63 Area C (F9):
                // chothe / chothi darja.
                "chothe darja",
                "chothi darja"),
            "عالیہ اول" to listOf("عالیہ اول", "aaliya awwal", "aaliya awal", "درجہ خامسہ", "خامسہ", "khamisa", "سال پنجم", "پانچویں سال", "پانچواں سال",
                "panchwa saal", "panchwe saal",
                "panchwan saal", "saal panjam",
                "saal panjum", "panchvi saal",
                // Round 55 Area C (F10).
                "paanchvi saal",
                // Round 56 Area C (F10).
                "paanchwa saal",
                // Round 57 Area C (F10):
                // paanchwe / paanchwan.
                "paanchwe saal",
                "paanchwan saal",
                // Round 58 Area C (F9):
                // panchwaan saal.
                "panchwaan saal",
                // Round 59 Area C (F9).
                "panchway saal",
                "panchvin saal",
                // Round 60 Area C (F9).
                "panchveen saal",
                // Round 61 Area C (F9).
                "panchwa darja",
                "panchwe darja",
                "panchvi darja",
                "panchveen darja",
                // Round 62 Area C (F9):
                // panchwan darja.
                "panchwan darja",
                "پانچواں درجہ",
                "پانچویں درجہ",
                // Round 63 Area C (F9):
                // paanchwa / paanchwe /
                // paanchvi / paanchwan /
                // panchway / panchvin
                // darja.
                "paanchwa darja",
                "paanchwe darja",
                "paanchvi darja",
                "paanchwan darja",
                "panchway darja",
                "panchvin darja",
                // Round 64 Area C (F8):
                // paanchveen saal / darja.
                "paanchveen saal",
                "paanchveen darja"),
            "عالیہ دوم" to listOf("عالیہ دوم", "aaliya doum", "aaliya dom", "درجہ سادسہ", "سادسہ", "sadisa", "سال ششم", "چھٹے سال", "چھٹا سال",
                "chhata saal", "chhate saal",
                "chhatay saal", "saal shasham",
                "saal shashum", "chhati saal",
                "chhathi saal", "چھٹی سال",
                // Round 58 Area C (F9):
                // chhathwa / chhathwaan saal.
                "chhathwa saal",
                "chhathwaan saal",
                // Round 60 Area C (F9).
                "chhatvin saal",
                "chhathvin saal",
                // Round 61 Area C (F9).
                "chhata darja",
                "chhate darja",
                "chhati darja",
                "chhathi darja",
                // Round 62 Area C (F9):
                // chhatha darja / saal.
                "chhatha darja",
                "chhatha saal",
                "چھٹا درجہ", "چھٹے درجہ",
                "چھٹی درجہ",
                // Round 63 Area C (F9):
                // chhathwa / chhathwaan
                // darja.
                "chhathwa darja",
                "chhathwaan darja",
                // Round 64 Area C (F8):
                // chhatay / chhatvin /
                // chhathvin darja.
                "chhatay darja",
                "chhatvin darja",
                "chhathvin darja"),
            "عالمیہ اول" to listOf("عالمیہ اول", "aalmiya awwal", "aalmiya awal", "درجہ سابعہ", "سابعہ", "sabia", "سال ہفتم", "ساتویں سال", "ساتواں سال",
                "satwa saal", "satwe saal",
                "saatwa saal", "saal haftum",
                "satvi saal", "saatvi saal",
                // Round 57 Area C (F10):
                // saatwaan.
                "saatwaan saal",
                "satwaan saal",
                // Round 58 Area C (F9):
                // saatwe saal.
                "saatwe saal",
                // Round 59 Area C (F9).
                "saatway saal",
                "saatvin saal",
                // Round 60 Area C (F9).
                "saatveen saal",
                // Round 61 Area C (F9).
                "satwa darja",
                "satwe darja",
                "satvi darja",
                "saatveen darja",
                // Round 62 Area C (F9):
                // saatwa darja.
                "saatwa darja",
                "ساتواں درجہ",
                "ساتویں درجہ",
                // Round 63 Area C (F9):
                // saatwe / saatway /
                // saatvi / saatvin /
                // saatwaan darja.
                "saatwe darja",
                "saatway darja",
                "saatvi darja",
                "saatvin darja",
                "saatwaan darja",
                // Round 64 Area C (F8):
                // satwaan / satvin darja.
                "satwaan darja",
                "satvin darja"),
            "عالمیہ دوم" to listOf("عالمیہ دوم", "aalmiya doum", "aalmiya dom", "درجہ ثامنہ", "سال ہشتم", "آٹھویں سال", "آٹھواں سال",
                "aathwa saal", "aathwe saal",
                "saal hashtum", "aathvi saal",
                // Round 57 Area C (F10):
                // aathwaan.
                "aathwaan saal",
                // Round 58 Area C (F9):
                // aathway saal.
                "aathway saal",
                // Round 59 Area C (F9).
                "aathvin saal",
                // Round 60 Area C (F9).
                "aathveen saal",
                // Round 61 Area C (F9).
                "aathwa darja",
                "aathwe darja",
                "aathvi darja",
                "aathveen darja",
                // Round 62 Area C (F9):
                // aathwan darja / saal.
                "aathwan darja",
                "aathwan saal",
                "آٹھواں درجہ",
                "آٹھویں درجہ",
                // Round 63 Area C (F9):
                // aathway / aathvin /
                // aathwaan darja
                // (aathvi darja already
                // read).
                "aathway darja",
                "aathvin darja",
                "aathwaan darja"),
            "تخصص فی الفقہ" to listOf("تخصص فی الفقہ", "تخصص فی الفقه", "تخصص", "takhassus", "takhasus", "specialization", "specialisation")
        )
        private val DARJA_CONTEXT_TRIGGERS: List<Pair<String, List<String>>> = listOf(
            "عامہ دوم" to listOf("ثانیہ", "saniya"),
            "خاصہ دوم" to listOf("رابعہ", "rabia"),
            "عالمیہ دوم" to listOf("ثامنہ", "samina")
        )
        private val DARJA_CONTEXT_WORDS = listOf("darja", "درجہ", "سال", "year")
        // English "X year" / "Nth year" / "year N" / "darja N" forms.
        // Fix 298: the ordinal regexes allow an optional hyphen, so
        // "third-year books" parses darja 3 like "third year books".
        private val ENGLISH_YEAR_REGEX = Regex(
            // Round 59 Area C (F9):
            // third darja / third saal
            // name the year like third
            // year.
            "\\b(first|second|third|fourth|" +
                "fifth|sixth|seventh|eighth)" +
                "[\\s-]*(?:year|darja|saal)\\b"
        )
        private val ORDINAL_YEAR_REGEX = Regex(
            // Round 59 Area C (F9): 3rd
            // darja / 3rd saal likewise.
            "\\b([1-8])(st|nd|rd|th)" +
                "[\\s-]*(?:year|darja|saal)\\b"
        )
        // Round 31 Area C (P4): hyphen forms parse too —
        // "darja-3" / "year-3" named no darja before.
        // Round 56 Area C (F10): "year:3" /
        // "year number 3" / "darja:3" /
        // "darja number 3" name the year like
        // "saal:3" / "saal number 3".
        // Round 57 Area C (F10): year=3 /
        // darja=3 / saal=3, year.3 and
        // year num 3 (num beside number/
        // no, = and . beside : # -) name
        // the year like year:3.
        // Round 58 Area C (F9): | / _ + ~
        // separate like : # = . -
        // (year|3, year/3, year_3, year+3,
        // year~3, darja/saal twins).
        private val YEAR_NUM_REGEX = Regex(
            "\\byear(?:\\s+(?:number|num|no)\\.?)?" +
                "[\\s:#=\\.\\|/_+~@&*%;,$!?^\\\\()\\[\\]<>{}-]*([1-8])\\b"
        )
        private val DARJA_NUM_REGEX = Regex(
            "\\bdarja(?:\\s+(?:number|num|no)\\.?)?" +
                "[\\s:#=\\.\\|/_+~@&*%;,$!?^\\\\()\\[\\]<>{}-]*([1-8])\\b"
        )
        // Round 54 Area C (F10): numeric saal
        // forms — "saal 3" / "saal-3" / "3rd
        // saal" / سال ۳ (digits folded first)
        // named no darja while "darja 3" /
        // "year 3" did.
        private val SAAL_NUM_REGEX = Regex(
            // Round 55 Area C (F10):
            // "saal:3" / "saal number 3".
            "\\bsaal(?:\\s+(?:number|num|no)\\.?)?" +
                // Round 56 Area C (F10):
                // "saal #3". Round 57:
                // saal=3 / saal.3 / saal num 3.
                // Round 58 (F9): | / _ + ~ too.
                "[\\s:#=\\.\\|/_+~@&*%;,$!?^\\\\()\\[\\]<>{}-]*([1-8])\\b"
        )
        private val ORDINAL_SAAL_REGEX = Regex(
            "\\b([1-8])(?:st|nd|rd|th)[\\s-]*saal\\b"
        )
        private val URDU_SAAL_NUM_REGEX = Regex(
            // Round 55 Area C (F10):
            // سال نمبر ۳ / سال:۳.
            "(?<![\\p{L}\\p{N}])سال" +
                // Round 57 Area C (F10):
                // سال #۳ / سال =۳ beside
                // سال نمبر ۳ / سال:۳.
                // Round 58 (F9): سال۔۳ /
                // سال/۳ and kin.
                "(?:\\s+نمبر)?[\\s:#=\\.۔\\|/_+~@&*%;,$!?^\\\\()\\[\\]<>{}-]*([1-8])" +
                "(?![0-9])"
        )
        // Round 57 Area C (F10): درجہ ۳ /
        // درجہ نمبر ۳ / درجہ:۳ name the
        // darja like darja 3 (digits fold
        // first, so درجہ 3 reads too).
        private val URDU_DARJA_NUM_REGEX = Regex(
            "(?<![\\p{L}\\p{N}])درجہ" +
                // Round 58 Area C (F9):
                // درجہ۔۳ / درجہ/۳ name the
                // darja like درجہ ۳.
                "(?:\\s+نمبر)?[\\s:#=\\.۔\\|/_+~@&*%;,$!?^\\\\()\\[\\]<>{}-]*([1-8])" +
                "(?![0-9])"
        )
        // Round 58 Area C (F9): spelled
        // numbers name the year too —
        // year three / darja three /
        // saal teen (English one-eight
        // and Roman ek/do/teen/char/
        // paanch/chhe/saat/aath).
        private val SPELLED_YEAR_REGEX = Regex(
            // Round 59 Area C (F9):
            // year number three / saal
            // number teen name the year
            // like year three.
            "\\b(?:year|darja|saal)" +
                "(?:\\s+(?:number|num|no)\\.?)?" +
                // Round 60 Area C (F9):
                // year number: three — a
                // separator after number
                // names the year too.
                "[\\s:#=\\.\\|/_+~@&*%;,$!?^\\\\-]+" +
                "(one|two|three|four|five|six|" +
                // Round 61 Area C (F9): aik
                // beside ek.
                "seven|eight|ek|aik|do|teen|char|" +
                "chaar|panch|paanch|chhe|chhay|" +
                "saat|aath)\\b"
        )
        private val SPELLED_TO_ORDINAL = mapOf(
            "one" to "first", "ek" to "first",
            // Round 61 Area C (F9).
            "aik" to "first",
            "two" to "second", "do" to "second",
            "three" to "third",
            "teen" to "third",
            "four" to "fourth",
            "char" to "fourth",
            "chaar" to "fourth",
            "five" to "fifth",
            "panch" to "fifth",
            "paanch" to "fifth",
            "six" to "sixth", "chhe" to "sixth",
            "chhay" to "sixth",
            "seven" to "seventh",
            "saat" to "seventh",
            "eight" to "eighth",
            "aath" to "eighth"
        )
        // Round 60 Area C (F9): Urdu
        // spelled numbers name the year
        // too — سال تین / درجہ تین
        // (ایک دو تین چار پانچ چھ سات
        // آٹھ), نمبر optional.
        private val URDU_SPELLED_YEAR_REGEX = Regex(
            "(?<![\\p{L}\\p{N}])(?:سال|درجہ)" +
                "(?:\\s+نمبر)?" +
                "[\\s:#=\\.۔\\|/_+~@&*%;,$!?^\\\\-]*" +
                "(ایک|دو|تین|چار|پانچ|چھ|سات|آٹھ)" +
                "(?![\\p{L}\\p{N}])"
        )
        private val URDU_SPELLED_TO_ORDINAL = mapOf(
            "ایک" to "first", "دو" to "second",
            "تین" to "third", "چار" to "fourth",
            "پانچ" to "fifth", "چھ" to "sixth",
            "سات" to "seventh",
            "آٹھ" to "eighth"
        )
        private val ENGLISH_ORDINAL_TO_LABEL = mapOf(
            "first" to "عامہ اول", "second" to "عامہ دوم",
            "third" to "خاصہ اول", "fourth" to "خاصہ دوم",
            "fifth" to "عالیہ اول", "sixth" to "عالیہ دوم",
            "seventh" to "عالمیہ اول", "eighth" to "عالمیہ دوم"
        )
        // English course-year label -> canonical Urdu stage label
        // (same table as above; bare "Khasa"/"Aalmiya"/... without a
        // number deliberately map to nothing — ambiguous).
        private val ENGLISH_YEAR_TO_LABEL = mapOf(
            "first year" to "عامہ اول", "second year" to "عامہ دوم",
            "third year" to "خاصہ اول", "fourth year" to "خاصہ دوم",
            "fifth year" to "عالیہ اول", "sixth year" to "عالیہ دوم",
            "seventh year" to "عالمیہ اول", "eighth year" to "عالمیہ دوم",
            "specialization in fiqh" to "تخصص فی الفقہ"
        )
        // Fallback + fetch: the label's words in Roman script (the
        // seeded keywords carry both scripts). Ordinal variants cover
        // the "awwal"/"awal" and "doum"/"dom" spellings in the data.
        private val DARJA_ROMAN_WORDS: Map<String, Pair<String, List<String>>> = mapOf(
            "عامہ اول" to ("aama" to listOf("awwal", "awal")),
            "عامہ دوم" to ("aama" to listOf("doum", "dom", "doam")),
            "خاصہ اول" to ("khasa" to listOf("awwal", "awal")),
            "خاصہ دوم" to ("khasa" to listOf("doum", "dom", "doam")),
            "عالیہ اول" to ("aaliya" to listOf("awwal", "awal")),
            "عالیہ دوم" to ("aaliya" to listOf("doum", "dom", "doam")),
            "عالمیہ اول" to ("aalmiya" to listOf("awwal", "awal")),
            "عالمیہ دوم" to ("aalmiya" to listOf("doum", "dom", "doam")),
            "تخصص فی الفقہ" to ("takhassus" to emptyList()),
            // Round 39 Area C (F1): the shipped specific
            // stages are canonical labels too — a stored
            // darja naming one decides outright in
            // entryDarjaMatches (its year field still says
            // "First year" on متوسطہ/تخصص rows, which
            // used to accept them under عامہ اول). The
            // Roman pair is the title/keyword fallback:
            // stage word + the subject word the shipped
            // keywords carry.
            "تخصص فی الحدیث" to
                ("takhassus" to listOf("hadith", "hadeeth")),
            "تخصص فی التفسیر" to
                ("takhassus" to listOf("tafseer", "tafsir")),
            "تخصص فی العلوم العربیۃ" to
                ("takhassus" to listOf("arabiya", "arabic")),
            "تخصص فی التوقیت" to
                ("takhassus" to listOf("tauqeet", "tawqeet")),
            "تخصص فی الفقہ والاقتصاد الاسلامی" to
                ("takhassus" to listOf("iqtisad", "economics")),
            "تخصص فی الاقتصاد الاسلامی" to
                ("takhassus" to listOf("iqtisad", "economics")),
            "تخصص فی الاقتصادیات" to
                ("takhassus" to listOf("iqtisadiyat", "economics")),
            "متوسطہ سال اول" to
                ("mutawassita" to listOf("awwal", "awal", "first")),
            "متوسطہ سال دوم" to
                ("mutawassita" to listOf("doum", "dom", "second")),
            "دورۃ التجوید والقراۃ سال اول" to
                ("tajweed" to listOf("first", "awwal", "awal")),
            "دورۃ التجوید والقراۃ سال دوم" to
                ("tajweed" to listOf("second", "doum", "dom")),
            "دورۃ التجوید والقراۃ" to
                ("tajweed" to emptyList()),
            "ابتدائیہ" to ("ibtidaiya" to emptyList()),
            "کلیۃ الشریعہ" to
                ("kulliyatush" to listOf("shariah", "sharia")),
            "دورہ حدیث" to ("dawra" to listOf("hadith", "hadeeth"))
        )

        // Words that name a TYPE (not a book) — dropped from the
        // fetch tokens and from the named-book tokens when a hard
        // filter is present, so they cannot dilute the OR-fetch.
        // Round 44 Area C (F3): derived from the
        // shared BOOK_TYPE_SYNONYMS table (query
        // triggers + their plurals), plus "past" —
        // a type word the table carries only inside
        // past_paper. Import-only "book" stays out.
        private val TYPE_WORDS = (
            BOOK_TYPE_SYNONYMS
                .filter { it.queryTrigger }
                .flatMap { entry ->
                    if (entry.allowPlural) {
                        listOf(
                            entry.synonym,
                            entry.synonym + "s",
                            entry.synonym + "es"
                        )
                    } else {
                        listOf(entry.synonym)
                    }
                } + "past"
            ).map { stripArabicDiacritics(it) }.toSet()
        private val AUDIENCE_WORDS =
            (BOYS_AUDIENCE_WORDS + GIRLS_AUDIENCE_WORDS)
                .map { stripArabicDiacritics(it) }.toSet()
        // Single tokens that are darja words, never book words —
        // dropped from the fetch tokens and the named-book tokens.
        private val DARJA_TOKEN_WORDS = setOf(
            "darja", "ula", "saniya", "salisa", "rabia", "khamisa",
            "sadisa", "sabia", "samina", "first", "second", "third",
            "fourth", "fifth", "sixth", "seventh", "eighth", "year",
            // Round 44 Area C (F4): ninth/tenth ride
            // like the rest of the ordinal family —
            // left in, they gated bookTokens on a
            // name match no title carries.
            "ninth", "tenth",
            "1st", "2nd", "3rd", "4th", "5th", "6th", "7th", "8th",
            "9th", "10th",
            "سال", "اولیٰ", "ثانیہ", "ثالثہ", "رابعہ", "خامسہ",
            "سادسہ", "سابعہ", "ثامنہ", "عامہ", "خاصہ", "عالیہ",
            "عالمیہ", "اول", "دوم", "سوم", "aama", "khasa", "aaliya",
            "aalmiya", "awwal", "awal", "doum", "dom", "takhassus",
            // Round 53 Area C (F11): the Roman
            // saal words are darja words too —
            // "pehla saal ki kitab" kept pehla/
            // saal as name tokens.
            "saal", "pehla", "pehle", "dusra",
            "dusre", "doosra", "doosre", "teesra",
            "teesre", "chautha", "chauthe",
            "panchwa", "panchwe", "panchwan",
            "chhata", "chhate", "chhatay",
            "satwa", "satwe", "saatwa", "aathwa",
            "aathwe", "soum", "soom", "chaharam",
            "chaharum", "panjam", "panjum",
            "shasham", "shashum", "haftum",
            "hashtum",
            // Round 54 Area C (F10): feminine
            // saal ordinals are darja words.
            "pehli", "dusri", "doosri", "teesri",
            "chauthi", "panchvi", "chhati",
            "chhathi", "satvi", "saatvi", "aathvi",
            // Round 55 Area C (F10):
            // paanchvi + the Urdu masculine/
            // oblique saal ordinals are darja
            // words, never book tokens.
            "paanchvi",
            // Round 56 Area C (F10):
            // paanchwa + پہلا / دوسرا are
            // darja words, never book tokens.
            "paanchwa", "پہلا", "دوسرا",
            // Round 57 Area C (F10): the
            // oblique Urdu ordinals and the
            // new Roman saal spellings are
            // darja words, never book
            // tokens; درجہ / num likewise.
            "پہلے", "دوسرے", "تیسرے",
            "چوتھے", "چھٹے", "درجہ", "num",
            "paanchwe", "paanchwan",
            "saatwaan", "satwaan",
            "aathwaan", "tisra", "tisre",
            "chotha", "chothe",
            "پہلی", "دوسری", "تیسری", "چوتھی",
            "چھٹی", "تیسرا", "چوتھا", "پانچواں",
            "پانچویں", "چھٹا", "ساتواں", "ساتویں",
            "آٹھواں", "آٹھویں",
            // Round 58 Area C (F9): the new
            // saal spellings and spelled
            // year numbers are darja words,
            // never book tokens.
            "tisri", "chothi", "panchwaan",
            "chhathwa", "chhathwaan",
            "saatwe", "aathway", "three",
            "teen",
            // Round 59 Area C (F9): the
            // new saal spellings and the
            // spelled numbers are darja
            // words, never book tokens.
            "pehlay", "doosray", "teesray",
            "chauthay", "panchway",
            "saatway", "panchvin",
            "saatvin", "aathvin",
            "one", "two", "four", "five",
            "six", "seven", "eight", "ek",
            "char", "paanch", "chhe",
            "saat", "aath",
            // Round 60 Area C (F9): the
            // new saal spellings and the
            // Urdu spelled numbers are
            // darja words, never tokens.
            "chhatvin", "chhathvin",
            "panchveen", "saatveen",
            "aathveen",
            // Round 61 Area C (F9): aik
            // and the darja ordinals are
            // darja words, never tokens.
            "aik", "chautha", "panchwa",
            "chhata", "satwa", "aathwa",
            // Round 62 Area C (F9):
            // chhatha / aathwan are
            // darja words, never tokens.
            "chhatha", "aathwan",
            // Cluster C (R64): satvin /
            // paanchveen joined the darja
            // trigger phrases (satvin darja,
            // paanchveen saal/darja) but
            // never this token table, so
            // parseSmartFilters kept them
            // as book tokens and the name
            // gate demanded them in every
            // title. Trigger/token parity.
            "satvin", "paanchveen",
            "ایک", "دو", "تین", "چار",
            "پانچ", "چھ", "سات", "آٹھ",
            // Round 40 Area C (NEW1): shipped Roman
            // synonym spellings are darja words too.
            "aamma", "doam",
            "takhasus", "specialization", "specialisation", "تخصص",
            // Round 39 Area C (F1): the specific-stage
            // words are darja words, not book words —
            // left in bookTokens they gated every
            // متوسطہ/ابتدائیہ result on a name match.
            // حدیث/تجوید stay content words (hadith /
            // tajweed books are searched by them).
            "متوسطہ", "mutawassita", "ابتدائیہ",
            "ibtidaiya", "ibtedaiya", "کلیۃ", "الشریعہ"
        // Round 24 Area C (P2): folded form (اولیٰ -> اولی,
        // matching the stripped/folded query token).
        ).map { stripArabicDiacritics(it) }.toSet()

        // Fix 306 (book -> subject past papers, owner 5 Dec 2026):
        // past papers are exam papers named by SUBJECT (Fiqh, Nahw,
        // ...), not by book — so "Bahar-e-Shariat ka past paper"
        // finds no paper under the book's own name. The subject's
        // search tokens, both scripts (the papers carry both — the
        // export enriches the Roman forms where a paper only had
        // the Urdu one). Keys are the subject; the values are the
        // tokens the second pass fetches on.
        private val SUBJECT_TOKENS: Map<String, List<String>> = mapOf(
            "FIQH" to listOf("fiqh", "fiqah", "الفقہ", "فقہ"),
            "NAHW" to listOf("nahw", "naho", "النحو", "نحو"),
            "SARF" to listOf("sarf", "الصرف", "صرف"),
            "TAFSEER" to listOf("tafseer", "tafsir", "التفسیر", "تفسیر"),
            "HADITH" to listOf("hadees", "hadith", "hadis", "الحدیث", "حدیث"),
            "AQEEDAH" to listOf("aqeedah", "aqeeda", "aqida", "العقیدۃ", "عقیدہ", "عقائد"),
            "MANTIQ" to listOf("mantiq", "المنطق", "منطق")
        // Round 24 Area C (P2): fetch tokens in folded form
        // (العقیدۃ -> العقیدہ, like the stored fetch text).
        ).mapValues { (_, tokens) ->
            tokens.map { stripArabicDiacritics(it) }
        }
        // A book entry's stored topic -> subject. The file carries
        // topics once regenerated (the v1 file has them blank, so
        // the map below does the work until then). Lowercased on
        // lookup; both scripts.
        private val TOPIC_TO_SUBJECT: Map<String, String> = mapOf(
            "fiqh" to "FIQH", "فقہ" to "FIQH",
            "tafseer" to "TAFSEER", "tafsir" to "TAFSEER", "تفسیر" to "TAFSEER",
            "hadith" to "HADITH", "hadees" to "HADITH", "حدیث" to "HADITH",
            "aqeedah" to "AQEEDAH", "aqaed" to "AQEEDAH", "aqaid" to "AQEEDAH",
            "عقیدہ" to "AQEEDAH", "عقائد" to "AQEEDAH",
            "nahw" to "NAHW", "نحو" to "NAHW",
            "sarf" to "SARF", "صرف" to "SARF",
            "mantiq" to "MANTIQ", "منطق" to "MANTIQ"
        ).mapKeys { (topic, _) -> stripArabicDiacritics(topic) }
        // Famous nisaab book -> subject. Keys are the book's name
        // tokens (Roman + Urdu, both ہ/ۃ spellings where they vary);
        // the LONGEST matching key wins, so "hidayah nahw" resolves
        // to Nahw, not to bare "hidayah" -> Fiqh. Only books whose
        // subject HAS past papers in the index — a book with no
        // papers resolves to nothing and the query ends exact-empty.
        private val BOOK_TO_SUBJECT: List<Pair<Set<String>, String>> = listOf(
            setOf("bahar", "shariat") to "FIQH",
            setOf("بہار", "شریعت") to "FIQH",
            setOf("hidayah", "nahw") to "NAHW",
            setOf("hidayat", "nahw") to "NAHW",
            setOf("ہدایہ", "النحو") to "NAHW",
            setOf("ہدایۃ", "النحو") to "NAHW",
            setOf("hidayah") to "FIQH",
            setOf("ہدایہ") to "FIQH",
            setOf("ہدایۃ") to "FIQH",
            setOf("quduri") to "FIQH",
            setOf("قدوری") to "FIQH",
            setOf("noor", "izah") to "FIQH",
            setOf("نور", "الایضاح") to "FIQH",
            setOf("kanz", "daqaiq") to "FIQH",
            setOf("کنز", "الدقائق") to "FIQH",
            setOf("jami") to "NAHW",
            setOf("جامع") to "NAHW",
            setOf("kafia") to "NAHW",
            setOf("kafiyah") to "NAHW",
            setOf("کافیہ") to "NAHW",
            setOf("mishkat") to "HADITH",
            setOf("mishkaat") to "HADITH",
            setOf("مشکوٰۃ") to "HADITH",
            setOf("bukhari") to "HADITH",
            setOf("بخاری") to "HADITH",
            setOf("muslim") to "HADITH",
            setOf("مسلم") to "HADITH",
            setOf("tirmidhi") to "HADITH",
            setOf("ترمذی") to "HADITH",
            setOf("abu", "dawood") to "HADITH",
            setOf("ابو", "داؤد") to "HADITH",
            setOf("ibn", "majah") to "HADITH",
            setOf("ابن", "ماجہ") to "HADITH",
            setOf("nasai") to "HADITH",
            setOf("نسائی") to "HADITH",
            setOf("jalalain") to "TAFSEER",
            setOf("jalalayn") to "TAFSEER",
            setOf("جلالین") to "TAFSEER",
            setOf("baydawi") to "TAFSEER",
            setOf("بیضاوی") to "TAFSEER",
            setOf("kashaf") to "TAFSEER",
            setOf("کشاف") to "TAFSEER",
            setOf("madarik") to "TAFSEER",
            setOf("مدارک") to "TAFSEER",
            setOf("nasafi") to "AQEEDAH",
            setOf("نسفی") to "AQEEDAH",
            setOf("aqaid") to "AQEEDAH",
            setOf("عقائد") to "AQEEDAH",
            setOf("tahzeeb") to "MANTIQ",
            setOf("تہذیب") to "MANTIQ",
            setOf("sullam") to "MANTIQ",
            setOf("سلم") to "MANTIQ"
        // Round 24 Area C (P2): name keys in folded form
        // (ہدایۃ/مشکوٰۃ -> ہدایہ/مشکوہ, like query tokens).
        ).map { (key, subject) ->
            key.map { stripArabicDiacritics(it) }.toSet() to subject
        }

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
        // Round 38 Area C (NEW-5): the number word of a
        // first-N phrase ("pehli teen jild") describes
        // the WANT like pehli/jild do — left in, "teen"
        // rode into the fetch as a name token (the
        // stored side skeletons it to "3", so the
        // whole-word fetch for "teen" missed and the
        // AND stage emptied). Dropped only in that
        // exact phrase, never as a standalone word.
        val dropNumberWords =
            firstNumberWordCount(query) != null
        // Round 39 Area C (F7): the digit of a reversed
        // set count ("bahar 3 set" / "۳ سیٹ") describes
        // the WANT like pehli teen does — left in, "3"
        // rode into the fetch as a name token and
        // crowded/poisoned it. Dropped only as that
        // count; a bare trailing volume digit stays.
        val setCountDigit = reversedSetCount(query)
            ?.toString()
        // Round 40 Area C (NEW5): the number WORD of
        // a reversed set count ("bahar teen set" /
        // بہار تین سیٹ) drops like its digit twin —
        // left in, "teen" rode into the fetch as a
        // name token and poisoned it.
        val setCountWord = reversedSetCountWord(query)
        // Round 19 Area C (P3-4): airaab folds before the
        // split (Mn marks shatter a vocalised word).
        // Round 19 Area C (P3-5): a year glued to an Urdu
        // word (پیپر2023) splits at the digit boundary, so
        // the year token and the type word both reach the
        // filters/fetch as themselves.
        val rawTokens = stripArabicDiacritics(
            normalizeUrduDigits(query.lowercase(Locale.ROOT))
        ).split(Regex("[^\\p{L}\\p{N}]+"))
            .flatMap { splitGluedCalendarYear(it) }
            .filter {
                it.isNotEmpty() &&
                    (it.length >= 2 || it.all { c -> c.isDigit() })
            }
        // Round 16 Area C (P3-3): a bare single digit IS a
        // volume ("Bahar-e-Shariat 2") — the length>=2 rule
        // dropped it, so every volume came back. Urdu
        // digits fold to ASCII above, so "۲" meets "2".
        val content = rawTokens.filter {
            it !in STOPWORDS &&
                !(dropNumberWords &&
                    it in FIRST_N_NUMBER_WORDS) &&
                it != setCountDigit &&
                it != setCountWord
        }
        // Round 39 Area C (F8): want-words drop only
        // when other content remains. A query of ONLY
        // want-words ("مکمل سیٹ" / "mukammal set") is
        // an exact-phrase title search — keep them as
        // the fetch tokens instead of tokenizing to
        // empty. (A digit beside them is content and
        // already kept above, so this fires only when
        // nothing else survived.)
        // Round 40 Area C (NEW4): the same when the
        // only surviving content is the set/volume
        // COUNT digit — مکمل 5 جلدیں / تمام 5 جلدیں /
        // مکمل سیٹ 2 tokenized to ["5"] / ["2"], a
        // bare digit fetch/score that matched every
        // book carrying that number and none of the
        // asked set. The want-words are the fetch
        // tokens; the count digit describes the want
        // (isSetRequest / firstVolumesCount read it
        // from the raw query, as before).
        val tokens = when {
            content.isEmpty() ->
                rawTokens.filter {
                    it in SET_FETCH_WANT_WORDS
                }.ifEmpty {
                    // Round 42 Area C (F19): an
                    // all-stopword exact title
                    // (Kitab / کتاب / The Book)
                    // tokenized empty and answered
                    // not-available.
                    rawTokens.filter {
                        it in setOf(
                            "book", "books", "kitab",
                            "kitaab", "کتاب", "the"
                        )
                    }
                }
            content.all { tok ->
                tok.all { c -> c.isDigit() } &&
                    !isCalendarYearToken(tok)
            } && isSetRequest(query) ->
                rawTokens.filter {
                    it in SET_FETCH_WANT_WORDS
                }.ifEmpty { content }
            else -> content
        }
        return tokens.distinct().take(MAX_QUERY_TOKENS)
    }

    // Round 39 Area C (F7): the reversed set count —
    // a digit directly before the set noun ("3 set" /
    // "3 sets" / "۳ سیٹ"), or null. The set noun is
    // what makes it a count: a bare "3" is a volume,
    // and a bare "set" alone forms no set (see
    // isSetRequest). Bounded like every volume count.
    internal fun reversedSetCount(query: String): Int? {
        val normalized = normalizeUrduDigits(query)
        val match = Regex(
            "(?i)(\\d+(?:\\.\\d+)?)\\s*(sets|set|سیٹ)" +
                "(?![a-z\\u0600-\\u06FF])"
        ).find(normalized)
        if (match != null) return parseQueryVolumeMatch(match)
        // Round 40 Area C (NEW5): a number WORD before
        // the set noun counts like the digit — "bahar
        // teen set" / بہار تین سیٹ formed no set and
        // no count while "bahar 3 set" did. Whole
        // folded tokens, the first-N word table.
        return reversedSetCountWord(query)
            ?.let {
                if (it == "do") 2
                else FIRST_N_NUMBER_WORDS[it]
            }
    }

    // Round 40 Area C (NEW5): the number word of a
    // reversed set count, or null (see above).
    // Round 41 Area C (NEW2): the plural volume
    // nouns count like the set noun — "bahar teen
    // jilden" / بہار تین جلدیں / "bahar three
    // volumes" formed no set and no count while
    // the digit twins ("bahar 3 jilden", via
    // firstVolumesCount's reversed regex) did, and
    // "teen" rode into the fetch as a name token
    // and poisoned it. tokenize drops the word
    // through this same reader, like the set form.
    internal fun reversedSetCountWord(
        query: String
    ): String? {
        val words = foldedQueryTokens(query)
        // Round 38 Area C (NEW-5) root fix: a
        // number word before a SINGULAR volume
        // noun ("teen jild") is no first-N count
        // — the count forms are the plural/set
        // nouns ("teen jilden" / "teen set",
        // Rounds 40/41) and the pehli/first
        // phrase ("pehli teen jild", judged in
        // firstNumberWordCount). Round 42 widened
        // this reader to every VOLUME_NOUNS entry
        // and silently re-broke the Round 38
        // guard. Oblique plurals still count.
        val singularNouns = setOf(
            "jild", "volume", "vol", "hissa",
            "part", "جلد", "حصہ", "المجلد",
            "مجلد", "الجز", "جز"
        ).map { stripArabicDiacritics(it) }.toSet()
        for (i in 0 until words.size - 1) {
            // Roman do=2 ONLY beside a volume/set
            // noun (elsewhere it is the
            // verb/stopword).
            val isCount = words[i] in FIRST_N_NUMBER_WORDS ||
                words[i] == "do"
            if (isCount &&
                words[i + 1] in VOLUME_NOUNS &&
                words[i + 1] !in singularNouns
            ) return words[i]
        }
        return null
    }

    internal fun requestedType(query: String): String? {
        // Round 44 Area C (F3): the shared
        // BOOK_TYPE_SYNONYMS table, in its priority
        // order — the same table import
        // canonicalises with, so a type the query
        // asks for is a type a row can store.
        for (canonical in listOf(
            "sharh", "notes", "past_paper", "guide"
        )) {
            val hit = BOOK_TYPE_SYNONYMS.any { entry ->
                entry.canonical == canonical &&
                    entry.queryTrigger &&
                    // Round 45 Area C: Arabic type
                    // triggers segment-judge (حل in
                    // حلال/محل is no guide request);
                    // Latin triggers keep the word
                    // boundary rule.
                    if (entry.synonym.any {
                            it.code > 127
                        }
                    ) {
                        containsArabicSegmentTrigger(
                            query, entry.synonym
                        )
                    } else {
                        containsWordTrigger(
                            query, entry.synonym,
                            allowPlural = entry.allowPlural
                        )
                    }
            }
            if (hit) return canonical
        }
        return null
    }

    // Fix 295 (smart filters): the hard filters a natural request
    // carries. Parsed once from the raw query and applied in code
    // AFTER the keyword fetch (same pattern as the `active` filter —
    // no composite index, no new Firestore query shape). A filter
    // that matches NOTHING makes the outcome empty ("Not available
    // yet") — a filter is never silently ignored. With NO filter
    // present, behaviour is exactly as before.
    internal data class SmartFilters(
        val darjaLabel: String? = null,
        val calendarYear: Int? = null,
        val audience: String? = null,
        val requestedType: String? = null,
        // Tokens naming the book when a type is asked for
        // ("Bahar-e-Shariat ke notes" -> ["bahar", "shariat"]);
        // empty when no book is named.
        val bookTokens: List<String> = emptyList(),
        // Fix 306 (book -> subject fallback): the subject pass reuses
        // the same filters but gates on the SUBJECT, not the book —
        // the type-scoped subject fetch already guarantees the
        // subject, so the book-token gate is skipped for that pass.
        val skipBookGate: Boolean = false
    ) {
        // True when at least one filter actually narrows the results.
        // (Book tokens alone do NOT count — a plain name like
        // "Bahar-e-Shariat" is a best-match search, not a filter.)
        val hasAny: Boolean
            get() = darjaLabel != null || calendarYear != null ||
                audience != null ||
                (requestedType != null && bookTokens.isNotEmpty())
        // A precise list request ("that book's notes", "Third Year
        // notes", "2023 boys papers") is EXACT: only the asked type
        // comes back. A bare type request ("notes chahiye", no book /
        // darja / year) keeps the old behaviour — the asked type
        // first, then the book's other items.
        val typeIsHard: Boolean
            get() = requestedType != null &&
                (darjaLabel != null || calendarYear != null ||
                    audience != null || bookTokens.isNotEmpty())
    }

    internal fun parseSmartFilters(query: String, requested: String?): SmartFilters {
        val tokens = tokenize(query)
        return SmartFilters(
            darjaLabel = parseDarja(query),
            calendarYear = parseCalendarYear(query),
            audience = parseAudience(query),
            requestedType = requested,
            bookTokens = tokens.filter { tok ->
                tok !in TYPE_WORDS && tok !in AUDIENCE_WORDS &&
                    tok !in DARJA_TOKEN_WORDS && !isCalendarYearToken(tok) &&
                    // Round 16 Area C (P3-3): a bare volume digit
                    // is not a book-name word — keeping it in
                    // bookTokens made the name gate demand a "2"
                    // in every title/keyword ("Bahar notes 2"
                    // returned nothing).
                    !tok.all { c -> c.isDigit() }
            }
        )
    }

    // Fix 295: darja from the raw query -> canonical Urdu stage label,
    // or null when the query names no darja. Urdu/Arabic digits are
    // normalised first, so "درجہ ۳" parses like "darja 3".
    internal fun parseDarja(query: String): String? {
        val normalized = normalizeDigits(query).lowercase(Locale.ROOT)
        // Round 40 Area C (NEW1): exact shipped
        // synonym phrases decide before everything.
        for ((label, triggers) in DARJA_SYNONYM_TRIGGERS) {
            if (triggers.any {
                    containsWordTrigger(normalized, it)
                }
            ) return label
        }
        // Round 39 Area C (F1): a shipped specific stage
        // phrase decides FIRST. تخصص فی الحدیث parsed
        // تخصص فی الفقہ (bare تخصص below) and متوسطہ
        // سال اول / دورۃ التجوید والقراۃ سال اول
        // parsed عامہ اول (سال اول below); a
        // specialization query carrying "first year"
        // parsed عامہ اول through the English regex.
        for ((label, triggers) in DARJA_SPECIFIC_TRIGGERS) {
            if (triggers.any {
                    containsWordTrigger(normalized, it)
                }
            ) return label
        }
        // A specific-stage CONTEXT with no shipped
        // phrase matched (تخصص فی النحو, "specialization
        // in nahw first year", متوسطہ with no year):
        // the generic سال اول/دوم, English-year and
        // bare-تخصص triggers must not claim it for
        // عامہ/الفقہ — it names some other stage, so
        // no darja filter is the honest parse.
        val specificStageContext =
            containsWordTrigger(normalized, "تخصص") ||
                containsWordTrigger(normalized, "takhassus") ||
                containsWordTrigger(normalized, "takhasus") ||
                containsWordTrigger(normalized, "specialization") ||
                containsWordTrigger(normalized, "specialisation") ||
                containsWordTrigger(normalized, "متوسطہ") ||
                containsWordTrigger(normalized, "mutawassita") ||
                containsWordTrigger(normalized, "التجوید") ||
                containsWordTrigger(normalized, "tajweed")
        if (specificStageContext) {
            // Bare تخصص with NO subject named is still
            // the shipped الفقہ shorthand ("takhassus
            // ki kitab"); تخصص فی <subject> /
            // "specialization in <subject>" naming an
            // unshipped subject is not.
            val namesSubject =
                Regex("تخصص\\s+فی\\s+\\S+")
                    .containsMatchIn(
                        stripArabicDiacritics(normalized)
                    ) ||
                    Regex(
                        "(?i)\\b(?:takhassus|takhasus)\\s+" +
                            "(?:fil|fit|fi)\\s+\\S+"
                    ).containsMatchIn(normalized) ||
                    Regex(
                        "(?i)\\bspeciali[sz]ation\\s+in\\s+\\S+"
                    ).containsMatchIn(normalized)
            if (!namesSubject &&
                (containsWordTrigger(normalized, "تخصص") ||
                    containsWordTrigger(normalized, "takhassus") ||
                    containsWordTrigger(normalized, "takhasus") ||
                    containsWordTrigger(
                        normalized, "specialization"
                    ) ||
                    containsWordTrigger(
                        normalized, "specialisation"
                    ))
            ) return "تخصص فی الفقہ"
            return null
        }
        ENGLISH_YEAR_REGEX.find(normalized)?.let {
            return ENGLISH_ORDINAL_TO_LABEL[it.groupValues[1]]
        }
        ORDINAL_YEAR_REGEX.find(normalized)?.let {
            return ENGLISH_ORDINAL_TO_LABEL[
                when (it.groupValues[1]) {
                    "1" -> "first"; "2" -> "second"; "3" -> "third"
                    "4" -> "fourth"; "5" -> "fifth"; "6" -> "sixth"
                    "7" -> "seventh"; else -> "eighth"
                }
            ]
        }
        YEAR_NUM_REGEX.find(normalized)?.let {
            return ENGLISH_ORDINAL_TO_LABEL[
                when (it.groupValues[1]) {
                    "1" -> "first"; "2" -> "second"; "3" -> "third"
                    "4" -> "fourth"; "5" -> "fifth"; "6" -> "sixth"
                    "7" -> "seventh"; else -> "eighth"
                }
            ]
        }
        DARJA_NUM_REGEX.find(normalized)?.let {
            return ENGLISH_ORDINAL_TO_LABEL[
                when (it.groupValues[1]) {
                    "1" -> "first"; "2" -> "second"; "3" -> "third"
                    "4" -> "fourth"; "5" -> "fifth"; "6" -> "sixth"
                    "7" -> "seventh"; else -> "eighth"
                }
            ]
        }
        // Round 54 Area C (F10): numeric saal.
        for (regex in listOf(
            SAAL_NUM_REGEX, ORDINAL_SAAL_REGEX,
            URDU_SAAL_NUM_REGEX,
            URDU_DARJA_NUM_REGEX
        )) {
            regex.find(normalized)?.let {
                return ENGLISH_ORDINAL_TO_LABEL[
                    when (it.groupValues[1]) {
                        "1" -> "first"; "2" -> "second"
                        "3" -> "third"; "4" -> "fourth"
                        "5" -> "fifth"; "6" -> "sixth"
                        "7" -> "seventh"; else -> "eighth"
                    }
                ]
            }
        }
        // Round 58 Area C (F9): spelled
        // year numbers (year three /
        // saal teen).
        SPELLED_YEAR_REGEX.find(normalized)?.let {
            return ENGLISH_ORDINAL_TO_LABEL[
                SPELLED_TO_ORDINAL[it.groupValues[1]]
            ]
        }
        // Round 60 Area C (F9).
        URDU_SPELLED_YEAR_REGEX.find(normalized)
            ?.let {
                return ENGLISH_ORDINAL_TO_LABEL[
                    URDU_SPELLED_TO_ORDINAL[
                        it.groupValues[1]
                    ]
                ]
            }
        for ((label, triggers) in DARJA_ALWAYS_TRIGGERS) {
            if (triggers.any { containsWordTrigger(normalized, it) }) return label
        }
        // Context tier: bare ordinals that are also people's names
        // fire only with an explicit darja word in the query.
        if (DARJA_CONTEXT_WORDS.any { containsWordTrigger(normalized, it) }) {
            for ((label, triggers) in DARJA_CONTEXT_TRIGGERS) {
                if (triggers.any { containsWordTrigger(normalized, it) }) return label
            }
        }
        return null
    }

    // Fix 295: a 4-digit calendar year in the query (2023, 2024 ...),
    // or null. NOTE: this is NOT entry.year — that field holds the
    // COURSE year ("Fourth year", ...); the calendar year lives in
    // the title and the keywords ("قطبی پیپر-2019"), so the matcher
    // below checks title + keywords, never entry.year.
    // Round 19 Area C (P3-5): ONE calendar-year token rule
    // for the query parser, the tokenizer and the stored
    // matcher — they used to disagree (parseCalendarYear's
    // \\b accepted پیپر2023, containsCalendarYear's whole
    // token rejected it, so the filter parsed a year no
    // entry could ever match). The rule: a token carries a
    // year when it IS the year, or the year is glued to a
    // NON-LATIN word at a digit boundary (پیپر2023 /
    // 2023پیپر — Urdu titles glue the year on with no
    // space). Latin-glued (paper2023, paper2023x) and
    // longer numbers (12023, 20230) never carry a year:
    // a Latin word+digits is a code/name, not a year, and
    // accepting it would resurrect the Round 18 substring
    // bug.
    internal fun calendarYearInToken(token: String): Int? {
        val parts = splitGluedCalendarYear(token)
        if (parts.size == 1) {
            return token.takeIf { isCalendarYearToken(it) }
                ?.toIntOrNull()
        }
        return parts.firstOrNull { isCalendarYearToken(it) }
            ?.toIntOrNull()
    }

    /** Split پیپر2023 / 2023پیپر at the digit boundary;
     * every other token passes through whole. Round 20
     * Area C (P3-4): the rule itself lives in
     * LocalSearchEntities (splitGluedCalendarYearToken) so
     * the import/write fetch-text expansion judges by the
     * exact same rule as this tokenizer/matcher. */
    internal fun splitGluedCalendarYear(token: String): List<String> =
        splitGluedCalendarYearToken(token)

    internal fun parseCalendarYear(query: String): Int? {
        val normalized = stripArabicDiacritics(
            normalizeDigits(query).lowercase(Locale.ROOT)
        )
        return normalized
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .firstNotNullOfOrNull { calendarYearInToken(it) }
            ?.takeIf { it in 1900..2099 }
    }

    internal fun isCalendarYearToken(token: String): Boolean =
        token.matches(Regex("^(?:19|20)\\d\\d$"))

    // Round 18 Area C (P3-7): the year as a whole token
    // ("paper-2023", "پیپر ۲۰۲۳" after digit folding), never
    // a substring of a longer number/word.
    // Round 19 Area C (P3-5): plus the glued-Urdu form
    // above, judged by the same rule as the query parser.
    internal fun containsCalendarYear(text: String, year: Int): Boolean {
        return stripArabicDiacritics(normalizeDigits(text))
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .any { calendarYearInToken(it) == year }
    }

    // Fix 295: boys / girls from the query, or null. Urdu: لڑکوں /
    // طلبہ / بوائز (boys), لڑکیوں / طالبات / گرلز (girls).
    internal fun parseAudience(query: String): String? {
        // Round 42 Area C (F11): the shared synonym
        // table — singular, طالب/طالبہ, بنات/بنین,
        // خواتین, Roman ladke/ladki/larkay/
        // larkiyan and male/female parse too.
        // Round 43 Area C: longest-match audience
        // words — طالبہ/طالبات are girls only,
        // طالب boys only (see audienceWordsMatch).
        val boys = audienceWordsMatch(
            query, BOYS_AUDIENCE_WORDS
        )
        val girls = audienceWordsMatch(
            query, GIRLS_AUDIENCE_WORDS
        )
        return when {
            boys && girls -> null
            boys -> "boys"
            girls -> "girls"
            else -> null
        }
    }

    // Fix 295: Urdu/Arabic-Indic digits -> Western digits, for every
    // number parser above ("درجہ ۳", "پیپر ۲۰۲۳").
    // Round 30 Area C (P3): delegate to the shared
    // fullwidth-aware fold — this local copy was
    // fullwidth-blind, so "درجہ ３" / "２０２３ paper"
    // hard-filter parses failed while the tokenizer
    // (shared fold) read them fine.
    internal fun normalizeDigits(text: String): String =
        normalizeUrduDigits(text)

    // Fix 295: does this entry belong to the parsed darja? The stored
    // `darja` field wins; then the already-stored `yearUr` / `year`
    // (same label family — ~2,288 Drive docs carry them today, so the
    // filter works on today's data for most nisaab books even before
    // the backfill); last, the label's words in the title/keywords, in
    // either script ("خاصہ"+"اول", or "khasa"+"awwal").
    internal fun entryDarjaMatches(entry: BookEntry, label: String): Boolean {
        // Round 31 Area C (P4): a CANONICAL stored darja
        // decides (the stored field wins); a
        // NON-canonical one ("Sadisa" / "سادسہ" — a stage
        // name, not the عالیہ دوم label) used to return
        // false at once and never reach the yearUr /
        // year / title fallbacks that would have matched
        // it. Non-canonical falls through.
        val storedDarja = entry.darja.trim()
        if (storedDarja.isNotEmpty() &&
            storedDarja in DARJA_ROMAN_WORDS
        ) return storedDarja == label
        if (storedDarja == label) return true
        // Round 35 Area C (F5): the stored darja/yearUr
        // TEXT itself parses as a fallback source — a
        // non-canonical "Sadisa" / "Aama Awwal" /
        // "عامه اول" with a blank year and no darja words
        // in title/keywords matched no darja filter at
        // all.
        // Round 39 Area C (F1): a non-canonical stored
        // darja/yearUr naming a DIFFERENT known stage
        // decides outright — it no longer falls
        // through to the year field. Shipped متوسطہ /
        // تخصص rows carry year="First year" beside
        // their real stage, so the fallthrough accepted
        // them under عامہ اول (and a تخصص فی الحدیث
        // row under الفقہ). Supersedes the Round 31/35
        // true-only fallthrough for stage-naming text;
        // text naming no stage ("عامہ", "خاصہ") still
        // falls through exactly as before.
        if (storedDarja.isNotEmpty()) {
            parseDarja(storedDarja)?.let {
                return it == label
            }
        }
        val storedYearUr = entry.yearUr?.trim().orEmpty()
        if (storedYearUr.isNotEmpty() &&
            storedYearUr in DARJA_ROMAN_WORDS
        ) return storedYearUr == label
        if (storedYearUr == label) return true
        if (storedYearUr.isNotEmpty()) {
            parseDarja(storedYearUr)?.let {
                return it == label
            }
        }
        darjaLabelForYear(entry.year)?.let { return it == label }
        val haystack = (entry.title + " " + entry.keywords.joinToString(" ")).lowercase(Locale.ROOT)
        val urduWords = label.split(" ")
        if (urduWords.all { containsWordTrigger(haystack, it) }) return true
        val roman = DARJA_ROMAN_WORDS[label]
        if (roman != null) {
            val (stage, ordinals) = roman
            if (containsWordTrigger(haystack, stage) &&
                (ordinals.isEmpty() || ordinals.any { containsWordTrigger(haystack, it) })
            ) return true
        }
        return false
    }

    internal fun darjaLabelForYear(year: String?): String? =
        ENGLISH_YEAR_TO_LABEL[year?.trim()?.lowercase(Locale.ROOT)]

    // Fix 295: the fetch tokens for a parsed darja — the DISTINCTIVE
    // stage word only, both scripts ("خاصہ", "khasa"). The ordinal
    // word ("اول"/"awwal") is deliberately left out: it matches every
    // first-part darja and would only widen the OR-fetch.
    internal fun darjaFetchTokens(label: String): List<String> {
        // Round 39 Area C (F1): every تخصص label fetches
        // on تخصص (the shipped keywords carry it), and
        // دورۃ التجوید on تجوید — دورۃ alone is in
        // every course title and discriminates nothing.
        val urduStage = when {
            label.startsWith("تخصص") -> "تخصص"
            label.contains("التجوید") -> "تجوید"
            else -> label.split(" ").first()
        }
        val romanStage = DARJA_ROMAN_WORDS[label]?.first.orEmpty()
        return listOf(urduStage, romanStage).filter { it.isNotEmpty() }
    }

    // Fix 295: the Firestore fetch is an OR over the tokens — generic
    // words ("notes" matches 1,183 docs, "boys" 1,834) crowd the
    // fetched list out of the exact results. So when a hard filter is
    // present, the fetch uses only the DISCRIMINATING words: the darja
    // stage word, the calendar year, and the named-book tokens.
    // Audience + type are enforced in code below, never fetched on.
    // With no filter, the tokens pass through exactly as before.
    internal fun fetchTokensFor(filters: SmartFilters, tokens: List<String>): List<String> {
        // Round 17 Area C (P3): a bare digit token ("2" in
        // "Bahar-e-Shariat 2") is volume noise in the FETCH —
        // whole-word " 2 " matches every book carrying that
        // keyword and crowds the named book out of the LIMIT.
        // The digit still scores/filters in code
        // (requestedVolume); it only leaves the fetch when a
        // real word remains. A calendar year is discriminating
        // and stays (added explicitly below / kept here).
        val fetchable = tokens.filter {
            !it.all { c -> c.isDigit() } || isCalendarYearToken(it)
        }.ifEmpty { tokens }
        if (!filters.hasAny) return fetchable
        val extra = mutableListOf<String>()
        filters.darjaLabel?.let { extra += darjaFetchTokens(it) }
        filters.calendarYear?.let { extra += it.toString() }
        extra += filters.bookTokens
        val rest = fetchable.filter { tok ->
            tok !in TYPE_WORDS && tok !in AUDIENCE_WORDS &&
                tok !in DARJA_TOKEN_WORDS && !isCalendarYearToken(tok)
        }
        return (extra + rest).distinct().take(MAX_QUERY_TOKENS)
    }

    // Fix 295: every present filter must pass (AND). The book-name
    // gate ("is kitab ke notes") requires EVERY named token to
    // prefix-match a word of the entry's bookName/title/keywords —
    // the same prefix rule as the scorer, so "shariat" meets "شریعت"
    // through the bilingual keywords.
    internal fun matchesFilters(entry: BookEntry, filters: SmartFilters): Boolean {
        filters.darjaLabel?.let { if (!entryDarjaMatches(entry, it)) return false }
        filters.calendarYear?.let { year ->
            // Round 18 Area C (P3-7): token-boundary year
            // match — substring contains accepted 12023 /
            // 20230 / paper2023x as the year 2023.
            if (!containsCalendarYear(entry.title, year) &&
                entry.keywords.none { containsCalendarYear(it, year) }
            ) return false
        }
        filters.audience?.let { aud ->
            // Round 11 Area C (P2-2): audience="students" (245
            // books) and "general" mean BOTH boys and girls — the
            // hard equality below excluded every one of them from
            // a boys/girls search. Blank counts as unstated and
            // falls through to the keyword fallback.
            // Round 45 Area C: a stored non-canonical
            // audience (طَالِبَات / وللطالبات /
            // طالبین / boys/girls / both — imported
            // before the import normalisation, or by
            // a producer that never canonicalised)
            // judges by the same query parse, never
            // exact-table only: it missed every
            // audience equality and this filter
            // excluded the row whole.
            val entryAudience = entry.audience
                ?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { raw ->
                    canonicalAudienceValue(raw)
                        ?: raw.lowercase(Locale.ROOT)
                }
            if (entryAudience != null) {
                if (entryAudience != aud &&
                    entryAudience !in BOTH_AUDIENCES
                ) return false
            } else {
                val haystack = (entry.title + " " + entry.keywords.joinToString(" ")).lowercase(Locale.ROOT)
                // Fix 298: the fallback must accept every audience word
                // parseAudience accepts — a book whose keywords say
                // "لڑکوں" (not "بوائز") used to fail the boys filter
                // and vanish from the results.
                // Round 10 Area C (P3-4): "talibaat" added — the
                // query parser accepts it (parseAudience) but the
                // entry fallback missed it, so a girls book whose
                // keywords say "talibaat" vanished from results.
                val hits = if (aud == "boys") {
                    BOYS_AUDIENCE_WORDS
                } else GIRLS_AUDIENCE_WORDS
                // Round 43 Area C: same longest-match
                // rule — a blank-audience طالبات book
                // no longer passes the boys fallback
                // through the طالب substring.
                if (!audienceWordsMatch(haystack, hits)) {
                    return false
                }
            }
        }
        if (filters.requestedType != null && filters.bookTokens.isNotEmpty() && !filters.skipBookGate) {
            val haystack = stripArabicDiacritics(
                (entry.bookName + " " + entry.title + " " +
                    entry.keywords.joinToString(" ")).lowercase(Locale.ROOT)
            ).split(Regex("[^\\p{L}\\p{N}]+"))
                .flatMap { splitGluedCalendarYear(it) }
                .filter { it.isNotEmpty() }
            if (!filters.bookTokens.all { tok ->
                    haystack.any { w -> bookKeywordMatches(w, tok) }
                }) return false
        }
        if (filters.typeIsHard && entry.type != filters.requestedType) return false
        return true
    }

    // Round 48 Area C: filter-then-limit for
    // the broader audience-darja fetch. Rows
    // arrive newest-first; each converts and
    // judges by the exact matchesFilters only
    // until [limit] genuine rows collect, so a
    // genuine row behind any number (within
    // the fetch bound) of false forms reaches
    // the scorer, and conversion cost stops
    // at the genuine cap instead of paying
    // for the whole over-fetch.
    internal fun filterAudienceFetch(
        entities: List<LocalBookEntity>,
        filters: SmartFilters,
        limit: Int = MAX_SET_RESULTS
    ): List<BookEntry> {
        val out = mutableListOf<BookEntry>()
        // Round 50 Area C (F8): cheap raw-row
        // pre-filter before toBookEntry() — a
        // 5,000-row over-fetch of false forms
        // ("general knowledge" x5,000) paid the
        // full conversion (keywords JSON parse +
        // normalise, volume judge, URL build)
        // for every row on every audience
        // search, though the audience/type/
        // stored-darja decisions read only raw
        // fields. The pre-filter only ever
        // REJECTS on a decision matchesFilters
        // makes from those same raw fields
        // (entry.audience/type/darja are these
        // fields cleaned exactly as below);
        // anything undecided converts and
        // judges whole, so results are
        // identical. Audience decisions memoise
        // per distinct raw value in the fetch.
        // Residual, explicit: past 5,000 newest
        // false forms in one darja a genuine
        // row is still unreachable — shipped
        // data's largest darja is 362 rows, and
        // the bound is not raised unboundedly.
        val audiencePassCache =
            mutableMapOf<String, Boolean>()
        fun audiencePrePasses(
            entity: LocalBookEntity
        ): Boolean {
            val aud = filters.audience ?: return true
            val raw = cleanNullTextOrNull(entity.audience)
                ?.trim()?.takeIf { it.isNotEmpty() }
                ?: return true // keyword fallback decides
            return audiencePassCache.getOrPut(raw) {
                val entryAudience =
                    canonicalAudienceValue(raw)
                        ?: raw.lowercase(Locale.ROOT)
                entryAudience == aud ||
                    entryAudience in BOTH_AUDIENCES
            }
        }
        fun typePrePasses(
            entity: LocalBookEntity
        ): Boolean {
            if (!filters.typeIsHard) return true
            val cleanType = cleanNullText(entity.type)
                .trim().lowercase(Locale.ROOT)
                .ifBlank { "book" }
            return cleanType == filters.requestedType
        }
        fun darjaPrePasses(
            entity: LocalBookEntity
        ): Boolean {
            val label = filters.darjaLabel ?: return true
            // The stored-field decisions of
            // entryDarjaMatches, in its order;
            // no decision = title/keywords decide
            // after conversion.
            val storedDarja =
                cleanNullText(entity.darja).trim()
            if (storedDarja.isNotEmpty() &&
                storedDarja in DARJA_ROMAN_WORDS
            ) return storedDarja == label
            if (storedDarja == label) return true
            if (storedDarja.isNotEmpty()) {
                parseDarja(storedDarja)?.let {
                    return it == label
                }
            }
            val storedYearUr =
                cleanNullTextOrNull(entity.yearUr)
                    ?.trim().orEmpty()
            if (storedYearUr.isNotEmpty() &&
                storedYearUr in DARJA_ROMAN_WORDS
            ) return storedYearUr == label
            if (storedYearUr == label) return true
            if (storedYearUr.isNotEmpty()) {
                parseDarja(storedYearUr)?.let {
                    return it == label
                }
            }
            darjaLabelForYear(
                cleanNullTextOrNull(entity.year)?.trim()
                    ?.takeIf { it.isNotEmpty() }
            )?.let { return it == label }
            return true
        }
        for (entity in entities) {
            if (out.size >= limit) break
            if (!audiencePrePasses(entity) ||
                !typePrePasses(entity) ||
                !darjaPrePasses(entity)
            ) {
                continue
            }
            val entry = entity.toBookEntry()
            if (matchesFilters(entry, filters)) {
                out += entry
            }
        }
        return out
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
     *
     * Fix 295 (smart filters, owner order 4 Dec 2026): a natural
     * request carries HARD filters (darja / calendar year / audience /
     * the named book) parsed from the raw query and applied in code
     * after the keyword fetch — a filter that matches nothing empties
     * the outcome ("Not available yet"), never silently ignored. The
     * fetch itself uses only the discriminating words (darja stage
     * word, year, book name) so the OR-fetch does not crowd the exact
     * results out; audience + type are enforced in code. Filtered
     * queries take the set limit (30) and the Gemini-miss path below
     * is filtered the same way, so a filtered query never shows an
     * unfiltered book. The rerank needs no change: it only reorders
     * the already-filtered entries and cannot bring a filtered-out
     * book back.
     */
    // Fix 303 (offline rule, owner 15:10): isOnline skips the Gemini
    // miss path — offline, the keyword match shows directly and no
    // network call is attempted. Defaults to true so existing callers
    // keep working; the dialog passes its own connectivity state.
    suspend fun searchKeyword(query: String, isOnline: Boolean = true): BookSearchOutcome {
        // Round 1 Area C: online state is part of the key, and a miss
        // is never cached. Before, an offline miss (Gemini path
        // skipped) or a not-ready miss stuck for the 10-min TTL and
        // kept answering "Not available yet" after the net/data came
        // back.
        val key = cacheKey(query) + if (isOnline) "|online" else "|offline"
        // Round 17 Area C (P3): synchronized LRU access — see
        // QaRepository.searchKeyword.
        synchronized(searchCache) { searchCache[key] }?.let { cached ->
            // Round 12 Area C (P3-6): backwards clock = stale.
            if (isCacheFresh(cached.atMillis, System.currentTimeMillis(), SEARCH_CACHE_TTL_MILLIS)) {
                return cached.outcome
            }
        }
        val outcome = searchKeywordUncached(query, isOnline = isOnline)
        if (!outcome.searchFailed && outcome.entries.isNotEmpty() && !outcome.dataNotReady) {
            synchronized(searchCache) {
                searchCache[key] = CachedSearch(outcome, System.currentTimeMillis())
            }
        }
        return outcome
    }

    // Fix 306: the fetch itself — type-scoped when the query asks
    // for one hard type (past paper / notes / sharh / guide), so the
    // other types cannot crowd the wanted type out of the LIMIT (a
    // "fiqh past paper" fetch used to return 30 Fiqh notes/books and
    // zero past papers, because the LIMIT fills in row order). With
    // no hard type, the plain token fetch, exactly as before.
    private suspend fun fetchBooks(
        tokens: List<String>,
        limit: Int,
        filters: SmartFilters
    ): List<BookEntry> {
        // Fix 322 Step 10: two-stage fetch — a plain-name search
        // ("Bahar-e-Shariat") used to fetch OR + LIMIT 10 in file order,
        // so the first 10 excerpts/summaries crowded the actual volumes
        // (file positions 2200+) out of the scorer entirely. Stage 1
        // fetches the ALL-tokens matches with a wider pool (30, the set
        // limit) so the volumes reach the scorer; stage 2 fills with the
        // old OR fetch only when stage 1 is short of the caller's limit.
        // Single-token queries skip stage 2 (AND == OR there). A stage 2
        // throw never loses stage 1 (its own runCatching).
        val stage1Limit = maxOf(limit, MAX_SET_RESULTS)
        val stage1 = fetchBooksStage(tokens, stage1Limit, filters, matchAll = true)
        if (tokens.size <= 1 || stage1.size >= limit) return stage1
        val stage2 = runCatchingCancellable {
            fetchBooksStage(
                tokens, limit - stage1.size, filters, matchAll = false,
                excludeIds = stage1.map { it.id }
            )
        }.getOrDefault(emptyList())
        return (stage1 + stage2).distinctBy { it.id }
    }

    private suspend fun fetchBooksStage(
        tokens: List<String>,
        limit: Int,
        filters: SmartFilters,
        matchAll: Boolean,
        excludeIds: List<String> = emptyList()
    ): List<BookEntry> {
        return if (filters.typeIsHard && filters.requestedType != null) {
            bookDao.searchByTokensForType(
                buildTokenQueryForType(
                    "local_books",
                    "keywordsText",
                    filters.requestedType,
                    tokens,
                    limit,
                    matchAll,
                    excludeIds
                )
            ).map { it.toBookEntry() }
        } else {
            bookDao.searchByTokens(
                buildTokenQuery(
                    "local_books", "keywordsText", tokens, limit, matchAll, excludeIds
                )
            ).map { it.toBookEntry() }
        }
    }

    // Fix 306: the fallback when fetchTokensFor reduces to nothing
    // (a bare-audience / bare-type query — "girls past paper" leaves
    // no discriminating token). The old fallback used the RAW tokens,
    // so "paper" (on every past paper) and "notes" (on every note)
    // filled the LIMIT with the first 30 rows and the wanted results
    // never reached the filter. The fallback now prefers the
    // discriminating words (audience / darja words); the generic
    // type words are the last resort, only when nothing else exists
    // (a bare "papers" query, where any paper will do).
    internal fun fallbackTokens(tokens: List<String>): List<String> {
        // Round 17 Area C (P3): prefer non-digit words too —
        // a bare volume digit must not become the whole fetch.
        return tokens.filter { it !in TYPE_WORDS }
            .let { nonType ->
                nonType.filter { !it.all { c -> c.isDigit() } }
                    .ifEmpty { nonType }
            }
            .ifEmpty { tokens }
            .take(MAX_QUERY_TOKENS)
    }

    /**
     * Round 17 Area C (P3): prefix matching is for half-typed
     * WORDS. A single-character side ("2", "a") prefix-matched
     * everything starting with it ("2023", "21", "aaliya"),
     * and a digit token prefix-matched longer numbers — pure
     * noise in the scorer and the book-name gate. Exact match
     * always counts; prefix needs both sides >= 2 chars and
     * neither side all-digits.
     */
    internal fun bookKeywordMatches(keyword: String, token: String): Boolean {
        if (keyword == token) return true
        if (keyword.length < 2 || token.length < 2) return false
        if (keyword.all { it.isDigit() } || token.all { it.isDigit() }) {
            return false
        }
        return keyword.startsWith(token) || token.startsWith(keyword)
    }

    // Fix 306: the named book's subject — its stored topic first
    // (the file carries topics once regenerated; the v1 file has
    // them blank, so the map below does the work until then), else
    // the famous-book map (longest matching name wins). The book is
    // found by a no-type-filter keyword pass on the query's own
    // tokens — the top entry IS the named book. Null when the book
    // cannot be resolved — the caller then falls through to the
    // Gemini-miss path as before.
    private suspend fun resolvePastPaperSubject(
        query: String,
        tokens: List<String>,
        filters: SmartFilters,
        setRequest: Boolean,
        firstN: Int?,
        maxResults: Int
    ): String? {
        // The book is found by a bare keyword pass on the query's
        // own tokens — no filters at all (a darja in the query must
        // not narrow the book lookup: the Bahar book carries no
        // darja, and the darja still applies in the subject pass
        // itself). The top scored entry IS the named book.
        val bookPass = keywordPass(
            query, tokens, SmartFilters(), null, setRequest, firstN, maxResults
        )
        bookPass.entries.firstOrNull()?.topic?.trim()?.lowercase(Locale.ROOT)?.let { topic ->
            // Round 24 Area C (P2): topic judged folded too
            // (a stored عقيدة meets the عقیدہ key).
            TOPIC_TO_SUBJECT[stripArabicDiacritics(topic)]?.let { return it }
        }
        val bookTokens = filters.bookTokens.toSet()
        return BOOK_TO_SUBJECT
            .filter { (key, _) -> key.all { it in bookTokens } }
            .maxByOrNull { (key, _) -> key.size }
            ?.second
    }

    // Fix 301: one keyword pass (fetch + score + filter + order) — the
    // result of a single token set. searchKeywordUncached runs it with
    // the query's own tokens; Stage 2a runs it again with AI-understood
    // terms. `decisive` uses the same gate as before (Fix 296 twin:
    // top >= 4, or 3+ at twice the second).
    private data class KeywordPass(
        val entries: List<BookEntry> = emptyList(),
        val decisive: Boolean = false,
        val storedFailed: Boolean = false,
        val dataNotReady: Boolean = false
    )

    private suspend fun keywordPass(
        query: String,
        tokens: List<String>,
        filters: SmartFilters,
        requested: String?,
        setRequest: Boolean,
        firstN: Int?,
        maxResults: Int
    ): KeywordPass {
        // Fix 303: the books file may not have landed yet (first
        // launch, or offline) — the caller shows "Books are
        // downloading…" instead of "Not available yet".
        val dataNotReady = !LocalDataSync.isBooksReady(localDb)
        // The keyword fetch below is a whole-word LIKE over the
        // padded keyword text (Fix 303 — the Room equivalent of the
        // old single-field array-contains-any). The active flag is
        // filtered in code below. (Fix 299: a darja query takes the
        // equality branch instead — see below.)
        // Fix 282 (Round 13, R12-B-P2-2): the Firestore read is wrapped
        // — a Firestore failure (permission, timeout, outage) used to
        // throw out of search() and the caller showed a generic error.
        // Now a null snapshot (throw) is treated as empty, so execution
        // falls through to Gemini below — the same pattern QaRepository
        // got in Fix 277 (B-NEW-23). There is no live fallback any more
        // (owner order 3 Dec 15:17 PKT — DI live search OFF; the app
        // serves only the seeded index).
        // Fix 295: the fetch tokens are the discriminating words only
        // when a hard filter is present (see fetchTokensFor) — generic
        // words would match thousands of docs and crowd the exact
        // results out of the fetched list.
        // Fix 298: a bare-audience/bare-type query ("boys books")
        // reduces fetchTokensFor to [] — whereArrayContainsAny with an
        // empty list throws, the runCatching swallows it, and the user
        // gets "Not available yet" although matching books exist. Fall
        // back to the raw tokens in that case; the code filters below
        // still apply, so nothing unfiltered leaks through.
        // Fix 303 (local search): the fetch is Room now — same shapes
        // as the Firestore branches used to be, same limits, same
        // union. The keyword fetch is a whole-word LIKE over the
        // padded keyword text (the Room equivalent of
        // array-contains-any). The scorer + filters below are
        // untouched, so the ranking is exactly as before.
        // Fix 282 (Round 13, R12-B-P2-2): the local read is wrapped
        // — a Room failure used to throw out of search() and the
        // caller showed a generic error. A null list (throw) is
        // treated as empty, so execution falls through to Gemini
        // below — the same pattern QaRepository got in Fix 277
        // (B-NEW-23).
        // Fix 298: a bare-audience/bare-type query ("boys books")
        // reduces fetchTokensFor to [] — the DAO returns nothing for
        // an empty token list, so fall back to the raw tokens; the
        // code filters below still apply, so nothing unfiltered leaks
        // through.
        val entries: List<BookEntry>? = runCatchingCancellable {
            if (filters.darjaLabel != null) {
                // Fix 299: a darja query fetches by EQUALITY, not
                // keyword — the Room DAO mirrors it (darja [+ type],
                // orderBy createdAtMillis desc, limit 30). The scorer
                // + code filters below still run, so nothing
                // unfiltered leaks through; only the FETCH changes.
                val darjaEntries = bookDao.getByDarja(
                    filters.darjaLabel,
                    if (filters.typeIsHard) filters.requestedType else null,
                    MAX_SET_RESULTS
                ).map { it.toBookEntry() }
                // Fix 300: the darja branch above ignores bookTokens
                // and calendarYear — a darja + named-book/year query
                // ("2019 ke papers darja sadisa", "Hidayah ke notes
                // darja sadisa") fetches only the darja's 30 NEWEST
                // docs, so an OLDER matching doc is missed. When
                // either is present, ALSO run the keyword fetch and
                // UNION the two sets (dedup by doc id); the scorer +
                // code filters below run over the union exactly as
                // before. When neither is present, behaviour is
                // exactly Fix 299 (equality fetch only). The keyword
                // fetch has its own runCatching — if it throws, the
                // darja entries still stand (Fix 282 pattern).
                // NOTE: the union fetch uses fetchTokensFor MINUS the
                // darja stage word — every darja doc carries
                // "aaliya"/"عالیہ" (backfill), and the keyword fetch
                // returns docs grouped by keyword value (Fix 299 live
                // test), so the stage word would crowd the old doc
                // out of the fetched 30 again — the same crowding
                // Fix 299 removed. Only the DISCRIMINATING tokens
                // (named book + calendar year + other content words)
                // go into the union fetch.
                // Fix 306: the darja branch is a fast path, never the
                // only path — the `darja` field is blank on EVERY
                // past paper and almost every note, so the equality
                // fetch returns NOTHING for exactly the queries that
                // need it ("aaliya awwal past paper"). The keyword
                // fetch runs too whenever the equality fetch is
                // empty; the code filters below decide, using the
                // yearUr / year / keyword fallbacks in
                // entryDarjaMatches (a paper's yearUr carries its
                // darja even when the darja field is blank).
                // Round 40 Area C (NEW2): a SHORT equality
                // list unions too. Bare تخصص equality
                // returns its 12 darja-field rows, but
                // 230+ yearUr تخصص rows (darja blank)
                // never reached the scorer — the union
                // ran only when equality was EMPTY (or a
                // book/year narrowed it), so the cap-30
                // list showed at most 12. Whenever the
                // equality fetch is short of the cap,
                // the keyword union fills it; with no
                // discriminating token left, the fetch
                // falls back to the darja stage token
                // itself (both scripts), and the union
                // dedups by id exactly as before.
                // Round 41 Area C (NEW1): an AUDIENCE
                // filter unions too, even at a full
                // cap. The equality DAO has no
                // audience scope: عالمیہ دوم holds
                // 362 rows (347 girls, 15 boys), so a
                // boys query fetched the 30 newest —
                // all girls — and the audience filter
                // starved to empty while 15 boys rows
                // existed. The union tokens carry the
                // audience word (below), so the
                // keyword fetch reaches the boys rows
                // the equality cap crowded out.
                if (darjaEntries.size < MAX_SET_RESULTS ||
                    filters.bookTokens.isNotEmpty() ||
                    filters.calendarYear != null ||
                    filters.audience != null
                ) {
                    val audienceTokens =
                        if (filters.audience == null) {
                            emptyList()
                        } else {
                            tokens.filter {
                                it in AUDIENCE_WORDS
                            }.ifEmpty {
                                listOfNotNull(filters.audience)
                            }
                        }
                    val unionTokens = fetchTokensFor(filters, tokens)
                        .filter { it !in darjaFetchTokens(filters.darjaLabel) }
                        .let { discriminating ->
                            when {
                                discriminating.isEmpty() ->
                                    // The darja stage token,
                                    // plus any audience word
                                    // the query named —
                                    // "girls takhassus"
                                    // fetches girls+takhassus,
                                    // not the first 30
                                    // takhassus rows for the
                                    // audience filter to
                                    // starve on.
                                    (darjaFetchTokens(
                                        filters.darjaLabel
                                    ) + audienceTokens)
                                        .distinct()
                                audienceTokens.isEmpty() ->
                                    discriminating
                                // Round 41 Area C (NEW1):
                                // beside a named book/year
                                // the audience word rides
                                // too — fetchTokensFor
                                // drops it, so the union
                                // filled its cap with the
                                // other audience's rows.
                                else ->
                                    (discriminating +
                                        audienceTokens)
                                        .distinct()
                            }
                        }
                    val keywordEntries = runCatchingCancellable {
                        fetchBooks(
                            unionTokens,
                            if (setRequest || filters.hasAny) MAX_SET_RESULTS else maxResults,
                            filters
                        )
                    }.getOrDefault(emptyList())
                    // Round 42 Area C (F1): audience-
                    // scoped DAO stage — every
                    // recognised synonym, stored
                    // audience first, so the minority
                    // audience reaches the scorer
                    // however the query spelled it.
                    val audienceEntries =
                        if (filters.audience == null) {
                            emptyList()
                        } else {
                            runCatchingCancellable {
                                val synonyms = (
                                    if (filters.audience ==
                                        "boys"
                                    ) {
                                        BOYS_AUDIENCE_WORDS
                                    } else {
                                        GIRLS_AUDIENCE_WORDS
                                    }
                                ).map {
                                    stripArabicDiacritics(
                                        it.lowercase(Locale.ROOT)
                                    )
                                }.distinct()
                                // Round 48 Area C:
                                // broader bounded fetch,
                                // exact filter, then
                                // limit -- false forms
                                // (general knowledge /
                                // student union / both
                                // volumes) newest-first
                                // no longer crowd the
                                // genuine older row out.
                                filterAudienceFetch(
                                    bookDao.searchAudienceDarja(
                                        buildAudienceDarjaQuery(
                                            filters.darjaLabel,
                                            if (filters.typeIsHard) {
                                                filters.requestedType
                                            } else null,
                                            filters.audience,
                                            synonyms,
                                            AUDIENCE_DARJA_FETCH_LIMIT
                                        )
                                    ),
                                    filters
                                )
                            }.getOrDefault(emptyList())
                        }
                    (darjaEntries + audienceEntries +
                        keywordEntries).distinctBy { it.id }
                } else {
                    darjaEntries
                }
            } else {
                val fetchTokens = fetchTokensFor(filters, tokens).ifEmpty { fallbackTokens(tokens) }
                fetchBooks(
                    fetchTokens,
                    // Fix 294: a topic tap passes MAX_TOPIC_RESULTS (30) so
                    // the whole topic reaches the scorer; a plain search
                    // keeps MAX_RESULTS (10). Set requests keep their own
                    // limit above. Fix 295: a filtered query is a LIST
                    // request ("all Third Year notes") — it takes the set
                    // limit too, so the hard filter has a full list to
                    // narrow instead of the top 10.
                    if (setRequest || filters.hasAny) MAX_SET_RESULTS else maxResults,
                    filters
                )
            }
        }.getOrNull()
        // R12-B-P2-3 twin: a null list means the stored read THREW —
        // remember it, so the outcome can tell "read failed" from
        // "read empty" and the caller skips the unanswered log on
        // infra failure.
        val storedFailed = entries == null
        val requestedVol = requestedVolume(query)
        val scored = scoreEntries(entries.orEmpty(), tokens, requested)
        // Fix 295: hard filters narrow the scored list in code (same
        // pattern as the `active` filter). The decisive check below
        // runs on the FILTERED list — the list the user actually sees.
        // When a filter matches nothing, `filtered` is empty and the
        // pass returns empty — the caller (searchKeywordUncached)
        // falls through to the Stage 2a / Gemini-miss path, whose
        // results are filtered the same way, so a filtered query
        // never shows an unfiltered book.
        val filtered = if (filters.hasAny) {
            scored.filter { (entry, _) -> matchesFilters(entry, filters) }
        } else scored
        if (filtered.isNotEmpty()) {
            // Fix 288: keyword order shows at once; the rerank runs in
            // the background (rerankBooks) — never here. Set requests
            // keep volume order and never rerank; a decisive keyword
            // result skips the rerank entirely (top score >= 2x the
            // second, or a top match of 4+ keywords).
            // Fix 322 Step 10: the two-stage fetch widens the pool to 30
            // for a plain search (the old pool was 10) — cap the shown
            // list back to the old output size, so a plain search still
            // shows at most 10 and a set/topic/filtered one at most 30.
            val ordered = (if (setRequest) {
                // Round 13 (DI live search OFF): no mergeLiveSet any
                // more — the set is Drive-only. The same-volume dedup
                // lives inside orderSet (books only — Fix 295: notes
                // are never deduped).
                orderSet(filtered.map { (entry, _) -> entry }, firstN)
            } else {
                // Fix 277 (B-NEW-4): a single-volume request keeps only
                // that volume (when the index holds it), best match first.
                filterToVolume(filtered.map { (entry, _) -> entry }, requestedVol)
            }).take(if (setRequest || filters.hasAny) MAX_SET_RESULTS else maxResults)
            val top = filtered.first().second
            val second = filtered.getOrNull(1)?.second ?: 0
            val decisive = top >= 4 || (filtered.size >= 2 && top >= 3 && top >= 2 * second)
            return KeywordPass(
                entries = ordered,
                decisive = decisive,
                storedFailed = storedFailed,
                dataNotReady = dataNotReady
            )
        }
        return KeywordPass(storedFailed = storedFailed, dataNotReady = dataNotReady)
    }

    // Fix 295: applyFilters=false is for getBooksByTopic only — a
    // topic string ("تخصص فی الفقہ") must never be misread as a darja
    // filter, and a topic tap has no user query to parse filters from.
    private suspend fun searchKeywordUncached(
        query: String,
        maxResults: Int = MAX_RESULTS,
        applyFilters: Boolean = true,
        // Fix 303 (offline rule, owner 15:10): the Gemini-miss path
        // below is skipped offline — the keyword match is the whole
        // answer and no network call is attempted.
        isOnline: Boolean = true
    ): BookSearchOutcome {
        val tokens = tokenize(query)
        if (tokens.isEmpty()) {
            // Round 10 Area C (P3-3): twin of QaRepository — a
            // stopword/punctuation-only query must still report
            // data-not-ready while the books file downloads, or
            // the dialog shows "Not available yet" and logs the
            // request as unanswered.
            return BookSearchOutcome(
                dataNotReady = !LocalDataSync.isBooksReady(localDb)
            )
        }
        val setRequest = isSetRequest(query)
        val firstN = firstVolumesCount(query)
        val requested = requestedType(query)
        val requestedVol = requestedVolume(query)
        // Fix 295: hard filters parsed from the raw query (see
        // parseSmartFilters) — applied in code after the fetch below.
        val filters = if (applyFilters) parseSmartFilters(query, requested) else SmartFilters()
        val pass = keywordPass(query, tokens, filters, requested, setRequest, firstN, maxResults)
        if (pass.entries.isNotEmpty()) {
            return BookSearchOutcome(
                entries = pass.entries,
                rerankable = !setRequest && !pass.decisive && pass.entries.size >= 2,
                aiFindable = !setRequest && !pass.decisive && !pass.storedFailed,
                dataNotReady = pass.dataNotReady
            )
        }
        if (pass.dataNotReady) {
            // Fix 303: the books file has not landed yet — Gemini
            // would only search an empty index, so stop here; the
            // caller shows the downloading line instead of
            // "Not available yet" and does NOT log unanswered.
            return BookSearchOutcome(entries = emptyList(), dataNotReady = true)
        }
        // Fix 306 (book -> subject past papers, owner 5 Dec 2026):
        // a past-paper query naming a BOOK ("Bahar-e-Shariat ka
        // past paper") finds no paper under the book's own name —
        // the papers are exam papers named by SUBJECT (Fiqh, Nahw,
        // ...), not by book. When pass 1 is empty, resolve the
        // named book's subject — its stored topic first (live once
        // the file carries topics), else the famous-book map — and
        // run a second pass for that subject's past papers. Only
        // for past papers, only when a book was named, and only
        // before the Gemini-miss path (exact before AI).
        if (requested == "past_paper" && filters.bookTokens.isNotEmpty()) {
            val subject = resolvePastPaperSubject(
                query, tokens, filters, setRequest, firstN, maxResults
            )
            if (subject != null) {
                val subjectTokens = SUBJECT_TOKENS[subject].orEmpty()
                val subjectFilters = filters.copy(
                    bookTokens = subjectTokens,
                    skipBookGate = true
                )
                val second = keywordPass(
                    query, subjectTokens, subjectFilters, requested,
                    setRequest, firstN, maxResults
                )
                if (second.entries.isNotEmpty()) {
                    return BookSearchOutcome(
                        entries = second.entries,
                        rerankable = !setRequest && !second.decisive && second.entries.size >= 2,
                        aiFindable = !setRequest && !second.decisive && !second.storedFailed,
                        dataNotReady = second.dataNotReady
                    )
                }
            }
        }
        // Fix 303 (offline rule, owner 15:10): offline, the keyword
        // match is the whole answer — no Gemini call is attempted.
        if (!isOnline || !GeminiBookSuggest.isAvailable()) {
            // Round 13 (owner order 3 Dec 15:17 PKT — DI live search
            // OFF): no Gemini either — nothing more to try; the caller
            // shows "Not available yet".
            return BookSearchOutcome(entries = emptyList(), searchFailed = pass.storedFailed)
        }
        // Fix 253: the suggest-titles instruction comes from qa_config
        // when present (owner-editable, no app update needed).
        val config = runCatchingCancellable { QaConfigStore.fetch(context) }.getOrDefault(QaConfig(aiEnabled = false))
        // Fix 301 Stage 2a (miss): AI understands the query (Urdu
        // script, Roman Urdu or English) and returns search terms → a
        // SECOND keyword pass through the same scorer + filters (Fix
        // 300's union fetch still applies inside keywordPass). Only
        // for real user searches — a topic tap (applyFilters=false)
        // keeps its old path below. A decisive second pass wins at
        // once; a non-decisive one still reaches the dialog's
        // background rerank (aiFindable). suggestTitles stays the last
        // resort after this (2b).
        if (config.aiEnabled && applyFilters) {
            val found = runCatchingCancellable {
                GeminiBookSuggest.understandQuery(query, emptyList(), config.aiAskFindInstruction)
            }.getOrNull()
            if (found != null && found.terms.isNotEmpty()) {
                val second = keywordPass(
                    query,
                    tokenize(found.terms.joinToString(" ")),
                    filters,
                    requested,
                    setRequest,
                    firstN,
                    maxResults
                )
                if (second.entries.isNotEmpty()) {
                    return BookSearchOutcome(
                        entries = second.entries,
                        rerankable = !setRequest && !second.decisive && second.entries.size >= 2,
                        aiFindable = !setRequest && !second.decisive && !second.storedFailed,
                        dataNotReady = second.dataNotReady
                    )
                }
            }
        }
        // Round 1 Area C: aiEnabled=false gates EVERY Gemini path,
        // including suggestTitles — before, turning AI off still let
        // this last-resort call run on a miss.
        val titles = if (config.aiEnabled) {
            GeminiBookSuggest.suggestTitles(query, config.aiBookInstruction)
        } else {
            emptyList()
        }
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
                    val titleEntries = runCatchingCancellable {
                        // Fix 322 Step 10: the title lookup is the same
                        // fetch as the keyword passes — route it through
                        // fetchBooks so an AI-suggested exact title gets
                        // the two-stage treatment (AND first) instead of
                        // the old OR + LIMIT 10, which returned excerpts
                        // for the named book the same way.
                        fetchBooks(titleTokens, MAX_RESULTS, SmartFilters())
                    }.getOrNull() ?: return@async emptyList<BookEntry>()
                    scoreEntries(titleEntries, titleTokens, requestedType(title))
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
        // Fix 295: the Gemini-miss path is NOT exempt from the filters
        // — AI-suggested titles are narrowed the same way, so a
        // filtered query never shows an unfiltered book. (For a darja
        // filter this rarely yields anything — DI books carry no darja
        // words — but for a year filter it does: a title carrying the
        // year passes, and the outcome stays exact.)
        val aiFiltered = if (filters.hasAny) {
            aiEntries.filter { matchesFilters(it, filters) }
        } else aiEntries
        if (aiFiltered.isNotEmpty()) {
            // Round 13 Area C (P3-10): final cap like the
            // keyword pass — the per-title merge could exceed
            // MAX (whole title lists added before the break
            // check) and the set branch returned it uncapped.
            val ordered = (if (setRequest) {
                orderSet(aiFiltered, firstN)
            } else {
                filterToVolume(aiFiltered, requestedVol)
            }).take(
                if (setRequest || filters.hasAny) MAX_SET_RESULTS else maxResults
            )
            // Fix 288: no rerank on AI-suggested titles, as before.
            return BookSearchOutcome(entries = ordered, rerankable = false)
        }
        // Round 13 (owner order 3 Dec 15:17 PKT — DI live search OFF):
        // Drive + Gemini both empty — nothing more to try; the caller
        // shows "Not available yet".
        return BookSearchOutcome(entries = emptyList(), searchFailed = pass.storedFailed)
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
        // Round 35 Area C (F4): a combined volume keys on
        // ALL its numbers — "جلد 3/4" stripped to "جلد 3"
        // left "/4" in the base and keyed as no volume.
        val combinedVolumes =
            combinedBookVolumeNumbers(entry.volume)
                .ifEmpty {
                    titleCombinedBookVolumeNumbers(entry.title)
                }
        // Round 36 Area C (C2): an UNSAFE combined label
        // (mixed/decimal/comma/out-of-range) keys on its
        // whole normalized body — field form first, else
        // the title phrase — so "جلد 3-5/7" twins meet
        // and "3/1001" never merges with "3/4.5" or a
        // plain volume 3.
        val unsafeCombinedKey =
            unsafeCombinedBookVolumeKey(entry.volume)
                ?: titleUnsafeCombinedKey(entry.title)
        // Round 40 Area C (NEW10): an ordinal pair
        // (حصہ اول و دوم) keys on both numbers and
        // strips whole — stripping only حصہ اول
        // stranded و دوم in the base.
        val ordinalPairVolumes =
            ordinalPairBookVolumeNumbers(entry.volume)
                .ifEmpty {
                    ordinalPairBookVolumeNumbers(entry.title)
                }
        // Fix 282 (R12-B-P3-3): Urdu/Arabic digits are normalised
        // FIRST, so "جلد ۳" strips like "jild 3" (the old \d was
        // ASCII-only and the jild regex never matched it).
        // Round 30 Area C (P3): shared fold — the local
        // map was fullwidth-blind, so "Bahar Jild ２"
        // never stripped its volume and dedup missed.
        val digitsNormalised =
            // Round 59 Area C (F13): a
            // • · 、 。 list folds to the
            // slash form before the dot
            // fold, so its dedup base
            // strips like the slash twin.
            normalizeVolumeDigits(
                foldVolumeListSeparators(
                    normalizeUrduDigits(
                        entry.title.lowercase(
                            Locale.ROOT
                        )
                    )
                )
            )
        // Round 33 Area C (P4-1): the base folds through
        // the shared normalization (airaab/hamza variants
        // are one title — رسائل folds the same on the
        // ordinal and digit spellings below, or their
        // keys could never meet).
        var base = stripArabicDiacritics(digitsNormalised)
        // Round 35 Area C (F4): strip the combined phrase
        // whole, before the single-number strip below
        // can take its first number and strand the rest.
        // Round 36 Area C (C2/C4): the same whole strip
        // for an unsafe combined phrase and for the
        // parenthesized real form "جلد-(3/4)" — optional
        // parens, comma/decimal parts included, so no
        // stranded "/4" or "(3" rides into the base.
        if (combinedVolumes.isNotEmpty() ||
            unsafeCombinedKey != null ||
            titleHasCombinedLikeBookVolume(entry.title)
        ) {
            base = base.replace(
                Regex(
                    "(?i)(?:$BOOK_VOLUME_WORD_PATTERN)" +
                        "[\\s\\-:_]*\\(?\\s*-?\\d+(?:\\.\\d+)?" +
                        "(?:\\s*(?:" +
                            BOOK_VOLUME_COMBINED_SEPARATOR_PATTERN +
                            "|,|،)\\s*-?\\d+" +
                        "(?:\\.\\d+)?)+\\)?" +
                        // Round 51 Area C (F1): the
                        // تک postposition strips
                        // with its range, never
                        // stranded in the base.
                        "(?:\\s*(?:تک|tak)(?![a-z\\u0600-\\u06FF]))?"
                ),
                ""
            ).replace(
                // Round 37 Area C (F5): the reversed
                // phrase strips whole too — "کتاب
                // 3-5/7 جلد" kept 357 in the base and
                // never met its word-first twin.
                // Round 38 Area C (NEW-4): colon and
                // bounded-glued reversed forms strip
                // whole too ("کتاب 3/4: جلد" /
                // "کتاب 3/4jild" / "کتاب (3/4)جلد"),
                // generic-جز tail guard preserved.
                Regex(
                    "(?i)\\(?\\s*-?\\d+(?:\\.\\d+)?" +
                        "(?:\\s*(?:" +
                            BOOK_VOLUME_COMBINED_SEPARATOR_PATTERN +
                            "|,|،)\\s*-?\\d+" +
                        "(?:\\.\\d+)?)+\\)?" +
                        // Round 51 Area C (F1):
                        // reversed تک postposition
                        // ("3 سے 5 تک جلد") strips
                        // with its range too.
                        "(?:\\s*(?:تک|tak)(?![a-z\\u0600-\\u06FF]))?" +
                        "[\\s\\-_:]*" +
                        "(?:$BOOK_VOLUME_REVERSED_WORD_PATTERN)" +
                        "(?![a-z\\u0600-\\u06FF])"
                ),
                ""
            )
        }
        // Round 36 Area C (C4): the bare combined forms
        // real titles carry with NO volume word —
        // "(1-8)مجموعة الفتاوی", "(9-16)…", "جامع
        // الفتاویٰ 01 تا 08" — strip too, but ONLY when
        // a combined volume is already known (field or
        // title phrase) AND the bare phrase names that
        // same combined volume (its numbers are the
        // combined set, or its two endpoints span it).
        // An ordinary year range / number in a title
        // with no known combined volume never strips,
        // and a bare phrase naming different numbers
        // (a year span beside a 3/4 field) stays.
        if (combinedVolumes.isNotEmpty()) {
            base = stripBareCombinedPhrases(base, combinedVolumes)
        }
        // Round 49 Area C: ONE bracket-pair table
        // for the ordinal list and single strips
        // — fullwidth square/brace, angle,
        // double-angle, corner, tortoise-shell
        // and single guillemet pairs strip like
        // ()/[]/{} (part \uFF3Bfirst and
        // second\uFF3D parsed {1,2} but stripped
        // nothing); the closer must match.
        // Round 50 Area C (F4): the ONE shared
        // bracket-pair table (hawala wraps read
        // it too) — 〖〗/〘〙/〚〛/｢｣/⟪⟫ strip
        // like the rest; the closer must match.
        val ordinalBracketPairs =
            SHARED_BRACKET_PAIRS.map {
                it.first.toString() to
                    it.second.toString()
            }
        fun bracketedOrdinalSpan(inner: String): String =
            "(?:" + ordinalBracketPairs.joinToString("|") {
                (open, close) ->
                Regex.escape(open) + "\\s*" + inner +
                    "\\s*" + Regex.escape(close)
            } + "|" + inner + ")"
        // Round 50 Area C (F4): ordinal separators
        // and volume-word gaps read the ONE shared
        // separator table (hawala separators too)
        // plus the minus/tilde range families —
        // * # @ % ^ between ordinals and & + ~ ;
        // in the volume-word gap ("part&first and
        // second" parsed {1,2} but stranded the
        // tail) strip like the parse splits them.
        val sharedSepClassChars =
            // Round 51 Area C (F5): 、/。 live
            // in the ONE shared table now, no
            // private ordinal extra set.
            // Round 52 Area C (F5): the minus/
            // tilde private extra is gone too —
            // SHARED_LABEL_SEPARATOR_CHARS
            // carries the whole family now.
            SHARED_LABEL_SEPARATOR_CHARS
                .map { c ->
                    if (c in "\\]^-") "\\$c"
                    else c.toString()
                }.joinToString("")
        if (ordinalPairVolumes.isNotEmpty()) {
            // Round 42 Area C (F12): strip the whole
            // ordinal list/range span, either order —
            // a triple/range/reversed tail stranded
            // in the base and never met its twin.
            // Round 44 Area C (F4): strip the same
            // separators the parse reads (wa/and/
            // ta/to beside و/تا) — "part first and
            // second" parsed {1,2} but stripped only
            // "part first", stranding "and second"
            // in the base so the dedup twin missed.
            // Round 45 Area C: punctuation separators
            // strip like the parse reads them (the
            // parse splits on punctuation) — "part
            // first, second" / "first & second" /
            // "part: first and second" parsed {1,2}
            // but stripped only "part first",
            // stranding the tail in the dedup base.
            // Round 46 Area C: '.' and '۔' are
            // ordinal separators like ',' — "part
            // first. second" / حصہ اول۔ دوم parsed
            // {1,2} but stripped only the first.
            // Round 47 Area C: minus variants
            // (U+2212 etc., the parse range set)
            // strip like the hyphen.
            // Round 48 Area C: '~' (the parse range
            // separator) and U+2043 strip too --
            // "part first~third" parsed {1,2,3}
            // but stranded "~third" in the base.
            // Round 49 Area C: backslash,
            // underscore, equals and pipe (and
            // their fullwidth twins) strip like
            // the parse reads them — "part
            // first\\second" / "first_second" /
            // "first=second" / "first|second"
            // parsed {1,2} but stranded the
            // tail; the tilde family (wave
            // U+301C, swung U+2053, tilde
            // operator U+223C) strips like '~'.
            val ordinalSepChars =
                sharedSepClassChars
            // Round 51 Area C (F1): strip the
            // separators the parse now reads —
            // اور/aur list, سے/se/تک/till/
            // until/thru/through range — and
            // the trailing تک postposition
            // rides in the list span.
            // Round 52 Area C (F1): strip the
            // separators the parse now reads —
            // tak / إلى/حتى (folded الی/حتی in
            // this folded base) / up to / upto.
            val ordinalSepWords =
                // Round 53 Area C (F1): the
                // se-le-kar phrase strips whole,
                // longest first before سے/se.
                // Round 55 Area C (F1): the
                // se-le-kar / se le ke / se lay
                // kr / se lekr / سے لیکے / bare
                // le ke spellings strip too.
                "(?:سے\\s+لے\\s*کر|سے\\s+لیکر|" +
                    "سے\\s+لے\\s+کے|سے\\s+لیکے|" +
                    // Round 56 Area C (F1):
                    // سے لےکے / لےکے strip too.
                    "سے\\s+لےکے|لےکے|" +
                    "لے\\s*کر|لے\\s+کے|لیکر|لیکے|" +
                    "اور|و|تا|سے|تک|الی|حتی|wa|and|aur|" +
                    "se[\\s-]+le[\\s-]*kar|" +
                    "se\\s+le\\s*kar|se\\s+leke|" +
                    "se\\s+le\\s+kr|se\\s+le\\s+ke|" +
                    "se\\s+lay\\s+kar|se\\s+lay\\s+kr|" +
                    "se\\s+lekr|" +
                    // Round 56 Area C (F1):
                    // se lay ke / se-lay-kr and
                    // bare lay ke / le-kar /
                    // le-ke / lay-kr / laykr.
                    "se\\s+lay\\s+ke|" +
                    "se[\\s-]+lay[\\s-]+kr|" +
                    "le\\s*kar|leke|le\\s+kr|le\\s+ke|" +
                    "le-kar|le-ke|lay-kr|laykr|" +
                    "lay\\s+kar|lay\\s+ke|lekar|lekr|" +
                    // Round 57 Area C (F1):
                    // laykar / layke / se
                    // laykar / se layke /
                    // se-lay-ke / se-le-ke /
                    // se-le-kr / se-lay-kar /
                    // bare lay-kar / lay-ke /
                    // le-kr strip whole.
                    "se\\s+laykar|se\\s+layke|" +
                    "se-lay-ke|se-le-ke|" +
                    "se-le-kr|se-lay-kar|" +
                    "lay-kar|lay-ke|le-kr|" +
                    "laykar|layke|" +
                    // Round 58 Area C (F13):
                    // leker / leyke / leykar /
                    // se-leker / se-layker /
                    // se leker / lay-kr /
                    // le-ker / se-ley-ke strip
                    // whole like the parse.
                    "se-leker|se-layker|" +
                    "se\\s+leker|se-ley-ke|" +
                    "lay-kr|le-ker|" +
                    "leker|leyke|leykar|" +
                    // Round 59 Area C (F13):
                    // se-leykar / se leykar /
                    // ley-kar strip whole.
                    "se-leykar|se\\s+leykar|" +
                    "ley-kar|" +
                    // Round 60 Area C (F13):
                    // layker / leykr / se leykr /
                    // se-lekar / se-layke /
                    // se-leyke / ley-ke /
                    // se ley kar strip whole.
                    "se\\s+ley\\s+kar|" +
                    "se\\s+leykr|se-lekar|" +
                    "se-layke|se-leyke|ley-ke|" +
                    "layker|leykr|" +
                    // Round 61 Area C (F13):
                    // ley kr / se ley kr /
                    // lay-ker / ley-ker /
                    // lai kar strip whole.
                    "se\\s+ley\\s+kr|" +
                    "ley\\s+kr|lay-ker|" +
                    "ley-ker|lai\\s+kar|" +
                    "se\\s+lai\\s+kar|" +
                    // Round 62 Area C (F13):
                    // lai kr / lay kr /
                    // lai-kar / ley-kr strip
                    // whole.
                    "se\\s+lai\\s+kr|" +
                    "lai\\s+kr|" +
                    "se\\s+lay\\s+kr|" +
                    "lay\\s+kr|lai-kar|" +
                    "ley-kr|se\\s+lai-kar|" +
                    "se\\s+ley-kr|" +
                    // Round 63/64 Area C (F13/F11)
                    // root fix: the lai-ke family
                    // strips whole like the digit
                    // pattern and the ordinal parse
                    // already read it — "hissa
                    // awwal lai ke soum tak" parsed
                    // {1,2,3} but stranded
                    // "laikesoumtak" in the dedup
                    // base, so its twin missed.
                    "se-lai-ker|se-lai-kar|" +
                    "se\\s+lai\\s+ker|" +
                    "se-lai-kr|lai-kr|lai-ker|" +
                    "se\\s+lai\\s+ke|lai\\s+ke|" +
                    "se\\s+laikar|se\\s+laike|" +
                    "se\\s+laikr|laikar|laike|" +
                    "laikr|" +
                    // Longest first: "tak"
                    // before its prefix "ta"
                    // (the unsafe-key root).
                    "tak|ta|to|se|till|until|" +
                    "through|thru|up\\s+to|upto)"
            val ordinalSep =
                "(?:\\s*(?:[$ordinalSepChars]\\s*)+" +
                    "(?:$ordinalSepWords" +
                    "(?![a-z\\u0600-\\u06FF])" +
                    "[\\s$ordinalSepChars]*)?" +
                    "|\\s+(?:$ordinalSepWords" +
                    "(?![a-z\\u0600-\\u06FF])" +
                    "[\\s$ordinalSepChars]*)?" +
                    "|\\s*$ordinalSepWords" +
                    "(?![a-z\\u0600-\\u06FF])\\s*)"
            val ordinalList =
                "(?:$BOOK_VOLUME_ORDINAL_PATTERN)" +
                    "(?:$ordinalSep" +
                    "(?:$BOOK_VOLUME_ORDINAL_PATTERN))*" +
                    "(?:\\s*(?:تک|tak)(?![a-z\\u0600-\\u06FF]))?"
            // Round 46 Area C: a parenthesised
            // ordinal list strips whole too —
            // "part (first and second)" /
            // "(first and second) part" stranded
            // the tail in the dedup base.
            // Round 47 Area C: square brackets
            // likewise — "part [first and
            // second]" / "[first and second]
            // part" parsed {1,2} but stripped
            // nothing, dedup twin missed. The
            // closing bracket must match its
            // opener.
            // Round 48 Area C: braces and
            // fullwidth parens likewise --
            // "part {first and second}" /
            // "part \uFF08first and second\uFF09"
            // parsed {1,2} but stripped nothing.
            val bracketedOrdinalList =
                bracketedOrdinalSpan(ordinalList)
            // Round 49 Area C: slash/backslash/
            // underscore/equals/pipe gaps strip
            // like the parse splits them —
            // "part/first and second" and the
            // single "part/first" parsed but
            // stranded the ordinal in the base.
            base = base.replace(
                Regex(
                    "(?i)($BOOK_VOLUME_WORD_PATTERN)" +
                        "[\\s$sharedSepClassChars]*" +
                        bracketedOrdinalList
                ),
                ""
            ).replace(
                Regex(
                    "(?i)" + bracketedOrdinalList +
                        "[\\s$sharedSepClassChars]+" +
                        "($BOOK_VOLUME_WORD_PATTERN)"
                ),
                ""
            )
        }
        // Round 29 Area C (P3): strip a decimal volume
        // whole — "Jild 2.5" left ".5" behind and the 5
        // rode into the base key ("bahar5|").
        // Round 32 Area C (P3-1): حصہ/hissa/part strip
        // too (Latin word-boundaried), so "حصہ-18" and
        // "حصہ 18" share one dedup key.
        base = base.replace(
            // Round 35 Area C (F3): المجلد/الجزء strip
            // like جلد (shared pattern, folded forms
            // included for this folded base).
            // Round 39 Area C (F6): the نمبر/number and
            // parenthesized forms strip whole too —
            // "کتاب جلد (2)" / "کتاب جلد نمبر 2" kept
            // their stranded paren/نمبر/2 in the base
            // and never met the جلد 2 twin. The closing
            // paren is consumed only with its opener.
            Regex(
                "(?i)($BOOK_VOLUME_WORD_PATTERN)" +
                    BOOK_VOLUME_WORD_NUMBER_GAP +
                    "(?:\\(\\s*\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?\\s*\\)" +
                    "|\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)" +
                    // Round 62-64 root fix:
                    // a not-e exponent tail
                    // (jild 2ⓠ0) never strips
                    // its truncated prefix.
                    BOOK_VOLUME_EXPONENT_TAIL_GUARD
            ),
            ""
        )
        // Round 39 Area C (F6): the reversed single
        // strips whole too ("کتاب (2) جلد" / "کتاب
        // 2: جلد"), gated on a parsed volume like the
        // trailing-number strip below and singular-
        // only with the tail guard, so a count phrase
        // ("3 جلدیں" in a title) never strips.
        if (parsedVolume != null) {
            base = base.replace(
                Regex(
                    "(?i)(?:\\(\\s*\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?\\s*\\)" +
                        "|" + BOOK_VOLUME_CAPTURE_LOOKBEHIND + "\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)" +
                        BOOK_VOLUME_EXPONENT_TAIL_GUARD +
                        "[\\s\\-_:]*" +
                        "(?:$BOOK_VOLUME_REVERSED_SINGULAR_PATTERN)" +
                        "(?![a-z\\u0600-\\u06FF])"
                ),
                ""
            )
        }
        // Round 33 Area C (P4-1): an ordinal-word volume
        // strips like its digits — "رسائل رضویہ جلد اول"
        // and "رسائل رضویہ جلد 1" share one dedup key
        // (the key already carries the parsed volume).
        // Round 34 Area C (F1): volume-word-first strips
        // FIRST, like the parse — one alternation let
        // "عامہ اول جلد دوم" match اول+جلد and leave
        // "عامہ دوم", while its digit spelling
        // "عامہ اول جلد 2" left "عامہ اول", so the pair
        // never deduped. After جلد دوم is gone the
        // darja ordinal is no longer beside a volume
        // word and survives, exactly as in the digits.
        if (ordinalBookVolumeNumber(entry.title) != null) {
            // Round 40 Area C (NEW10): a parenthesised
            // ordinal strips too — shipped مقدمہ تفسیر
            // میزان الادیان جلد (اول) never met its
            // جلد 1 twin, the (اول) stranded in base.
            // Round 47 Area C: [ordinal] strips
            // like (ordinal), matching bracket.
            // Round 48 Area C: {ordinal} and
            // fullwidth-paren ordinal likewise.
            val bracketedOrdinal =
                bracketedOrdinalSpan(
                    "(?:$BOOK_VOLUME_ORDINAL_PATTERN)"
                )
            base = base.replace(
                Regex(
                    "(?i)($BOOK_VOLUME_WORD_PATTERN)" +
                        "[\\s$sharedSepClassChars]*" +
                        bracketedOrdinal
                ),
                ""
            ).replace(
                Regex(
                    "(?i)" + bracketedOrdinal +
                        "[\\s$sharedSepClassChars]+($BOOK_VOLUME_WORD_PATTERN)"
                ),
                ""
            )
        }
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
        // Round 35 Area C (F4): combined keys on every
        // number it carries, distinct from each single.
        // Round 36 Area C (C2): unsafe combined keys on
        // its whole label body, distinct from every
        // single and every other label.
        val volumeKey = parsedVolume?.toString()
            ?: combinedVolumes.sorted()
                .joinToString("/").ifEmpty { "" }
                .ifEmpty { unsafeCombinedKey.orEmpty() }
                .ifEmpty {
                    ordinalPairVolumes.sorted()
                        .joinToString("/")
                }
        return "$normalised|$volumeKey"
    }

    // Round 36 Area C (C2): the unsafe-combined key of
    // a title phrase ("… جلد 3-5/7"), or null when the
    // title carries no volume-word combined phrase, a
    // safe combined one, or the all-equal single.
    private fun titleUnsafeCombinedKey(title: String): String? =
        // Round 37 Area C (F5): shared extractor, both
        // orders — a reversed unsafe phrase keys on
        // its whole body like the word-first twin.
        unsafeCombinedBookVolumeKey(
            combinedLikePhraseBody(title)
        )

    // Round 36 Area C (C4): strip bare combined phrases
    // (parenthesized anywhere, تا/slash/hyphen forms)
    // from a dedup base — only a phrase naming the
    // KNOWN combined volume (see bookDedupKey).
    private fun stripBareCombinedPhrases(
        base: String,
        combinedVolumes: Set<Int>
    ): String {
        val phrase = Regex(
            "\\(?\\s*(\\d+)(?:\\s*(?:" +
                BOOK_VOLUME_COMBINED_SEPARATOR_PATTERN +
                ")\\s*(\\d+))+\\s*\\)?" +
                // Round 52-56 Area C (F1) root
                // fix: the tak postposition
                // strips with its bare range
                // ("Bahar 3 se le kar 5 tak"),
                // never stranded in the base —
                // the word-first/reversed strips
                // already consume it.
                "(?:\\s*(?:تک|तक|tak)" +
                "(?![a-z\\u0600-\\u06FF\\u0900-\\u097F]))?"
        )
        return phrase.replace(base) { match ->
            val numbers = Regex("\\d+").findAll(match.value)
                .mapNotNull { it.value.toIntOrNull() }.toList()
            val namesKnown = numbers.toSet() == combinedVolumes ||
                (numbers.size == 2 &&
                    combinedVolumes ==
                    (minOf(numbers[0], numbers[1])..
                        maxOf(numbers[0], numbers[1])).toSet())
            if (namesKnown) "" else match.value
        }
    }

    // Fix 277 (B-NEW-4): "Bahar-e-Shariat jild 2" — extract the single
    // volume number the user asked for. tokenize() drops "jild"
    // (stopword) and "2" (1 char), so without this the volume was lost
    // entirely and every volume came back unordered. Latin + Urdu digits.
    // Round 36 Area C (C2): the query carries a
    // combined-looking volume phrase that is NOT the
    // all-equal single volume ("jild 3/3" = volume 3
    // passes; "jild 3/4" / "3-5/7 جلد" do not).
    private fun hasUnsafeCombinedLikeQuery(
        query: String
    ): Boolean {
        // Round 37 Area C (F5): shared extractor, both
        // orders — detection knew "3/3 جلد" but the
        // word-first extraction read no body, judged
        // it unsafe, and requestedVolume /
        // firstVolumesCount refused the all-equal
        // single volume the word-first form allows.
        val body = combinedLikePhraseBody(query)
            ?: return false
        return boundedBookVolumeNumber(body) == null
    }

    internal fun requestedVolume(query: String): Int? {
        // Round 36 Area C (C2): a combined-looking
        // request ("jild 3/4", "جلد 3-5/7", "3/4 jild")
        // names several/unsafe volumes, never its first
        // number — no single-volume constraint, exactly
        // like the stored side. (The all-equal "jild
        // 3/3" is volume 3, judged by the match below
        // once the guard lets it through.)
        if (hasUnsafeCombinedLikeQuery(query)) return null
        // Round 38 Area C (NEW-4) root fix: an
        // all-equal combined phrase that survived
        // the guard above ("(3/3)جلد" / "3/3jild" /
        // "3/3: jild") IS that single volume, in
        // every order/form the shared extractor
        // reads — the single-volume regexes below
        // only met some forms by accident (the
        // second 3 of "3/3: jild") and read the
        // parenthesised reversed form as no
        // volume at all.
        combinedLikePhraseBody(query)?.let { body ->
            boundedBookVolumeNumber(body)?.let {
                return it
            }
        }
        // Round 40 Area C (NEW10): an ordinal-pair
        // request (حصہ اول و دوم) names both volumes,
        // never volume 1 alone.
        if (ordinalPairBookVolumeNumbers(query)
                .isNotEmpty()
        ) return null
        val normalized = normalizeVolumeDigits(query)
        // Round 29 Area C (P3): capture a decimal whole,
        // like the Round 28 stored side — "Jild 2.5" used
        // to truncate to volume 2. A fractional request is
        // unparseable as a volume: no volume constraint
        // (search proceeds over all volumes), never a
        // silent volume 2. "Jild 2.0" is volume 2, exactly
        // as stored.
        // Round 31 Area C (P4): hissa/part name a volume
        // too ("hissa 2" / "part 2"), a colon may join
        // the word and number ("jild:2"), and the number
        // may be an ordinal ("2nd jild" / "dusri jild" /
        // "دوسری جلد") — all parsed no volume before, so
        // every volume came back.
        // Round 32 Area C (P4-2): Latin volume words are
        // word-boundaried — "counterpart 2" matched the
        // "part" inside it and filtered to volume 2. The
        // reversed/ordinal forms also refuse a plural
        // suffix ("2 parts" / "2 جلدیں" is a count, not
        // volume 2).
        // Round 33 Area C (P4-6): hyphen/underscore join
        // the forms too — "2nd-jild" / "2-jild" /
        // "part_2" parsed no volume ("jild-2" already
        // did), so every volume came back.
        // Round 35 Area C (F3): المجلد/الجزء/جزء ask for
        // a volume like جلد — only beside a number (the
        // generic-جزء guard), reversed forms included.
        // Round 39 Area C (F6): the single-volume
        // colon/paren/نمبر forms — "2: jild" (reversed
        // colon, the combined twin), جلد (2) / "jild
        // (2)", "(2) جلد" / "(2)جلد", جلد نمبر 2 /
        // "jild number 2" / "jild no 2" — parsed no
        // volume while جلد 2 / "2 jild" did. Word-first
        // takes the shared gap + optional paren;
        // reversed takes the colon separator and the
        // parenthesized number, singular words only
        // with the plural/tail guard ("(2) جلدیں" is a
        // count, never volume 2).
        // Round 53 Area C (F9): captures carry
        // the sign — jild ⁻2 / ⁻2 jild is no
        // volume like jild -2, never 2.
        // Round 62-64 root fix: the exponent-
        // tail guard on every capture — a
        // not-e mark (jild 2ⓠ0) is no volume,
        // never the truncated 2, like the
        // field/manifest judges.
        val match = Regex(
            "(?i)($BOOK_VOLUME_WORD_PATTERN)" +
                "$BOOK_VOLUME_WORD_NUMBER_GAP\\(?\\s*" +
                "(-?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)" +
                BOOK_VOLUME_EXPONENT_TAIL_GUARD
        ).find(normalized)
            // Round 54 Area C (F8): a spaced
            // minus signs the reversed form
            // too — "- 2 jild" captured the
            // bare 2 while "-2 jild" is no
            // volume. The capture carries
            // the sign, spaced or glued.
            ?: Regex(
                "(?i)\\(\\s*(-\\s*\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?|\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)" +
                    BOOK_VOLUME_EXPONENT_TAIL_GUARD +
                    "\\s*\\)" +
                    "[\\s\\-_:]*" +
                    "($BOOK_VOLUME_REVERSED_SINGULAR_PATTERN)" +
                    "(?![a-zےیوں])"
            ).find(normalized)
            ?: Regex("(?i)" + BOOK_VOLUME_CAPTURE_LOOKBEHIND + "(-\\s*\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?|\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)" + BOOK_VOLUME_EXPONENT_TAIL_GUARD + "[\\s\\-_:]+(jild|المجلد|مجلد|جلد|volume|hissa|حصہ|part|الجزء|جزء|الجز|جز)(?![a-zےیوں])").find(normalized)
            ?: Regex("(?i)" + BOOK_VOLUME_CAPTURE_LOOKBEHIND + "(-\\s*\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?|\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)" + BOOK_VOLUME_EXPONENT_TAIL_GUARD + "(jild|المجلد|مجلد|جلد|volume|hissa|حصہ|part|الجزء|جزء|الجز|جز)(?![a-zےیوں])").find(normalized)
            ?: Regex("(?i)" + BOOK_VOLUME_CAPTURE_LOOKBEHIND + "(-\\s*\\d+|\\d+)(?:st|nd|rd|th)[\\s\\-_]*(jild|المجلد|مجلد|جلد|volume|hissa|حصہ|part|الجزء|جزء|الجز|جز)(?![a-zےیوں])").find(normalized)
            // Round 16 Area C (P3-3): bare trailing volume —
            // "Bahar-e-Shariat 2" names jild 2 without the word
            // jild. Only a trailing number after a real name,
            // and never beside a darja/year word ("saal 3",
            // "class 5", "2024" is out of the volume bound
            // anyway), so a class/year number cannot narrow
            // the results to one volume.
            ?: bareTrailingVolumeMatch(normalized)
        if (match == null) {
            ordinalWordVolume(normalized)?.let { return it }
            // Round 33 Area C (P4-1): volume word +
            // ordinal word ("جلد اول" / "jild awwal") is
            // that volume — the shared stored-side parse.
            ordinalBookVolumeNumber(normalized)?.let { return it }
        }
        // Round 14 Area C (P3-5): bounded — "jild 9999999999"
        // overflowed toIntOrNull to null (read as "all volumes")
        // and "jild 0" filtered to a volume that cannot exist.
        // Round 15 Area C (P2-1): the reversed form ("2 jild")
        // puts the digits in group 1 and the jild word in
        // group 2 — picking group 2 first read "jild" as the
        // number and returned null. Take the numeric group,
        // whichever side of the volume word it sits on.
        return parseQueryVolumeMatch(match)
    }

    // Round 31 Area C (P4): an ordinal WORD before a
    // volume word ("dusri jild" / "second volume" /
    // "تیسری جلد") is that volume. The volume word must
    // be present — a bare ordinal is a darja/name word
    // ("dusri kitab" names no volume), never a volume.
    private fun ordinalWordVolume(normalizedQuery: String): Int? {
        val ordinals = mapOf(
            "pehli" to 1, "pehla" to 1, "first" to 1, "پہلی" to 1, "پہلا" to 1,
            "dusri" to 2, "dusra" to 2, "doosri" to 2, "second" to 2,
            "دوسری" to 2, "دوسرا" to 2,
            "teesri" to 3, "teesra" to 3, "third" to 3, "تیسری" to 3, "تیسرا" to 3,
            "chauthi" to 4, "chautha" to 4, "fourth" to 4, "چوتھی" to 4, "چوتھا" to 4,
            "panchvi" to 5, "panchwin" to 5, "fifth" to 5, "پانچویں" to 5, "پانچواں" to 5,
            "chhati" to 6, "chhathi" to 6, "sixth" to 6, "چھٹی" to 6, "چھٹا" to 6,
            "saatvi" to 7, "saatwin" to 7, "seventh" to 7, "ساتویں" to 7, "ساتواں" to 7,
            "aathvi" to 8, "aathwin" to 8, "eighth" to 8, "آٹھویں" to 8, "آٹھواں" to 8,
            "naavi" to 9, "nauvi" to 9, "ninth" to 9, "نویں" to 9, "نواں" to 9,
            "dasvi" to 10, "daswin" to 10, "tenth" to 10, "دسویں" to 10, "دسواں" to 10
        )
        // Round 35 Area C (F3): Arabic volume words in
        // folded form (الجزء -> الجز), like the words
        // judged below.
        val volumeWords = listOf(
            "jild", "جلد", "volume", "vol", "hissa", "حصہ", "part",
            "المجلد", "مجلد", "الجز", "جز"
        )
        val words = stripArabicDiacritics(normalizedQuery.lowercase(Locale.ROOT))
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.isNotEmpty() }
        for (i in 0 until words.size - 1) {
            val volume = ordinals[words[i]] ?: continue
            if (words[i + 1] in volumeWords) return volume
        }
        return null
    }

    // Round 16 Area C (P3-3): the bare-volume match for
    // requestedVolume — a trailing 1-4 digit number after a
    // letter-bearing name, with no darja/year word in the
    // query. Returns a match whose group 1 is the digits, the
    // same shape requestedVolume already reads.
    private fun bareTrailingVolumeMatch(normalizedQuery: String): MatchResult? {
        val lower = normalizedQuery.lowercase(Locale.ROOT)
        val darjaOrYearWords = listOf(
            "saal", "year", "darja", "class", "سال", "درجہ", "جماعت"
        )
        if (darjaOrYearWords.any { containsWordTrigger(lower, it) }) return null
        // Round 29 Area C (P3): a trailing decimal is
        // captured whole — "Bahar-e-Shariat 2.5" matched
        // the bare 5 and filtered to volume 5.
        // Round 54 Area C (F8): "bahar - 2"
        // is a signed trailing number, no
        // volume, like "bahar -2" — the
        // bare capture took the 2 alone.
        val match = Regex(
            """(?:^|\s)(-\s*\d{1,4}(?:\.\d+)?|\d{1,4}(?:\.\d+)?)\s*$"""
        )
            .find(normalizedQuery.trim()) ?: return null
        val namePart = normalizedQuery.trim().substring(0, match.range.first)
        if (namePart.none { it.isLetter() }) return null
        return match
    }

    // Round 29 Area C (P3): the numeric group of a volume
    // query match, judged whole like the stored side
    // (Round 28): integral decimal (2.0) is that volume,
    // fractional (2.5) is no volume at all — the caller
    // proceeds unconstrained, never truncated to 2 (or,
    // bare-trailing, to the 5 after the dot). Bounded as
    // before (Round 14): overflow / 0 read as no volume.
    private fun parseQueryVolumeMatch(match: MatchResult?): Int? {
        // Round 59-64 Area C (F5/F11) root fix:
        // the capture carries an exponent
        // ("jild 2e1" after the ᴱ/ᴇ/Ⓔ/ₑ/ᵉ/𝐞
        // fold in normalizeVolumeDigits, judged
        // volume 20 on the stored side), but
        // this numeric-group judge rejected the
        // e/E/+ chars, so the query read no
        // volume at all. A volume word group
        // ("volume") still never qualifies —
        // it carries no digit.
        val digits = match?.groupValues?.drop(1)
            ?.firstOrNull { group ->
                group.isNotEmpty() &&
                    group.all {
                        c -> c.isDigit() || c == '.' ||
                            c == '-' || c == '+' ||
                            c == 'e' || c == 'E' ||
                            c.isWhitespace()
                    } &&
                    group.any { c -> c.isDigit() }
            } ?: return null
        val compact = digits.filter {
            !it.isWhitespace()
        }
        val number = compact.toLongOrNull()
            ?: compact.toDoubleOrNull()
                ?.takeIf { it.isFinite() && it == it.toLong().toDouble() }
                ?.toLong()
        return number
            ?.takeIf { it in 1L..MAX_BOOK_VOLUME.toLong() }?.toInt()
    }

    // Fix 277 (B-NEW-4): keep only the requested volume when at least
    // one entry carries it; otherwise return the list untouched (a
    // volume the index does not hold must not blank the results).
    internal fun filterToVolume(entries: List<BookEntry>, volume: Int?): List<BookEntry> {
        if (volume == null) return entries
        // Round 35 Area C (F4): a combined row matches
        // ANY of its numbers — jild 4 keeps the 3/4 row
        // instead of excluding the volume it contains.
        val kept = entries.filter { volume in volumeNumbers(it) }
        return if (kept.isNotEmpty()) kept else entries
    }

    // Fix 270: "tamam jilden" / "saari jilden" / "kul jilden" / "all
    // volumes" / "pehli N jild" / "first N volumes" — the user wants the
    // whole set (or its first N), not one book.
    // Round 36 Area C (C3): an Arabic volume word as a
    // whole folded token (المجلد/مجلد/الجزء->الجز/
    // جزء->جز) — see isSetRequest.
    // Round 38 Area C (NEW-5): whole folded tokens —
    // the Urdu set synonyms are judged as tokens,
    // never substrings (سب inside سبق, کل inside
    // کلاس name no set).
    private fun foldedQueryTokens(query: String): List<String> =
        stripArabicDiacritics(
            normalizeUrduDigits(query.lowercase(Locale.ROOT))
        ).split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.isNotEmpty() }

    private fun hasArabicVolumeWord(query: String): Boolean =
        foldedQueryTokens(query)
            .any {
                it in setOf("المجلد", "مجلد", "الجز", "جز")
            }

    internal fun isSetRequest(query: String): Boolean {
        // Round 42 Area C (F7/F8): shared volume-noun
        // and quantifier tables, whole folded
        // tokens — poora/sara/har/dono/both/each/
        // every and پورا/سارا/ہر/دونوں form the set
        // beside a volume/set noun like tamam does.
        val tokens = foldedQueryTokens(query)
        if (tokens.none { it in VOLUME_NOUNS }) {
            return false
        }
        if (reversedSetCount(query) != null) return true
        return tokens.any {
            it in SET_QUANTIFIERS ||
                it in setOf("pehli", "first", "پہلی")
        }
    }

    // Fix 270: "pehli 3 jild" / "first 3 volumes" -> 3.
    // Round 31 Area C (P4): "pehli jild" / "first
    // volume" (singular, no number) is the FIRST volume
    // only — it returned the whole set. A plural
    // ("pehli jilden" / "first volumes") keeps the
    // no-number all-volumes meaning.
    // Round 38 Area C (NEW-5): number WORDS in a
    // first-N phrase — "pehli teen jild" / "first
    // three volumes" / "پہلی تین جلدیں" read count
    // null (= ALL volumes) while the digit forms read
    // 3. Roman/English/Urdu words 1..20 (the shared
    // SEARCH_NUMBER_WORDS 1..10 plus 11..20 here),
    // judged as whole folded tokens between pehli/
    // first/پہلی and a volume/set noun, so "first
    // three chapters" and a bare "teen" count nothing.
    private fun firstNumberWordCount(query: String): Int? {
        val words = foldedQueryTokens(query)
        for (i in 0 until words.size - 2) {
            if (words[i] !in setOf("pehli", "first", "پہلی")) {
                continue
            }
            val count = if (words[i + 1] == "do") 2
                else FIRST_N_NUMBER_WORDS[words[i + 1]]
                    ?: continue
            if (words[i + 2] in VOLUME_NOUNS) return count
        }
        return null
    }

    internal fun firstVolumesCount(query: String): Int? {
        // Round 36 Area C (C2): "pehli 3/4 jild" is a
        // combined label, not first-3 — no count (the
        // no-number all-volumes meaning), never the
        // first number of the phrase.
        if (hasUnsafeCombinedLikeQuery(query)) return null
        // Round 40 Area C (NEW10): an ordinal pair is
        // a combined label, not a first-N count.
        if (ordinalPairBookVolumeNumbers(query)
                .isNotEmpty()
        ) return null
        // Round 38 Area C (NEW-5): number-word first-N.
        firstNumberWordCount(query)?.let { return it }
        // Round 40 Area C (NEW5): number-word reversed
        // set count ("bahar teen set" = first 3).
        reversedSetCountWord(query)
            ?.let {
                return if (it == "do") 2
                    else FIRST_N_NUMBER_WORDS[it]
            }
        // Round 42 Area C (F7) decision: dono/both
        // beside a volume noun = first two.
        val folded = foldedQueryTokens(query)
        if (folded.any { it in VOLUME_NOUNS } &&
            folded.any {
                it in setOf("dono", "both", "دونوں")
            }
        ) return 2
        val normalized = normalizeVolumeDigits(query)
        // Round 29 Area C (P3): decimal captured whole —
        // "pehli 2.5 jild" truncated to first 2; a
        // fractional count is unparseable (null = all
        // volumes, the no-number meaning), never first 2.
        val match = Regex("(?i)(pehli|first|پہلی)\\s*(\\d+(?:\\.\\d+)?)" + BOOK_VOLUME_EXPONENT_TAIL_GUARD).find(normalized)
            // Round 33 Area C (P3-3): the reversed count
            // reads hissa/part forms too ("3 hissay" /
            // "3 parts" / ۳ حصے), like jild.
            // Round 34 Area C (F2): oblique plurals in
            // the reversed count too ("3 hisse" /
            // "3 jildon"), like hissay/jilden.
            // Round 35 Area C (F2): جلدوں in the reversed
            // count, before جلد — "تمام 3 جلدوں" is the
            // first 3, like "3 jildon" / ۳ حصوں.
            // Round 36 Area C (C3): the Arabic volume
            // words in the reversed count, longest first
            // (المجلد before مجلد/جلد, الجزء/الجز before
            // جزء/جز) — "تمام 3 الجزء" / "3 مجلد" read no
            // count. The Arabic-letter lookahead keeps
            // جز inside جزیرہ (and جلد inside جلدی) from
            // counting; Latin glued forms are unchanged.
            // Round 39 Area C (F7): the set noun in the
            // reversed count too — "3 set" / "3 sets" /
            // "۳ سیٹ" read no count while "3 jild" did.
            ?: Regex("(?i)" + BOOK_VOLUME_CAPTURE_LOOKBEHIND + "(\\d+(?:\\.\\d+)?)" + BOOK_VOLUME_EXPONENT_TAIL_GUARD + "\\s*(المجلد|الجزء|مجلد|جزء|الجز|جز|jildon|jildoun|jild|jilden|جلدوں|جلدیں|جلد|volume|volumes|hisson|hissoun|hissa|hissay|hissain|hisse|حصہ|حصے|حصوں|part|parts|volumes|volume|vols|vol|sets|set|سیٹ)(?![a-z\\u0600-\\u06FF])").find(normalized)
        if (match == null) {
            // Round 32 Area C (P4-1): the suffix block is
            // not Latin-only — پہلی جلدیں / پہلی جلدوں
            // (plural, all volumes) matched پہلی جلد and
            // returned first-only, while "pehli jilden"
            // correctly read null. Urdu plural suffixes
            // (ے / یں / وں) block the singular too.
            val singularFirst = Regex(
                "(?i)(pehli|first|پہلی)\\s+(jild|المجلد|مجلد|جلد|volume|hissa|حصہ|part|الجزء|جزء|الجز|جز)(?![a-zےیوں])"
            ).containsMatchIn(normalized)
            if (singularFirst) return 1
        }
        // Round 14 Area C (P3-5): bounded — "jild 9999999999"
        // overflowed toIntOrNull to null (read as "all volumes")
        // and "jild 0" filtered to a volume that cannot exist.
        // Round 15 Area C (P2-1): the reversed form ("2 jild")
        // puts the digits in group 1 and the jild word in
        // group 2 — picking group 2 first read "jild" as the
        // number and returned null. Take the numeric group,
        // whichever side of the volume word it sits on.
        return parseQueryVolumeMatch(match)
    }

    // Fix 270: a set is the named book's volumes only (not its sharh /
    // guides), in volume order (1, 2, 3 …), unnumbered entries last.
    // When the user asked for the first N, only those N are returned.
    internal fun orderSet(entries: List<BookEntry>, firstN: Int?): List<BookEntry> {
        val volumes = entries.filter { it.type == "book" }
        val base = if (volumes.isNotEmpty()) volumes else entries
        val sorted = base.sortedWith(
            // Round 35 Area C (F4): a combined row sorts
            // at its first volume, not unnumbered-last.
            compareBy<BookEntry> {
                volumeNumbers(it).minOrNull() ?: Int.MAX_VALUE
            }
                .thenBy { it.title }
        )
        // Fix 295 (owner 4 Dec 2026 — "multiple notes for one book stay
        // separate"): each notes PDF is its own result, NEVER merged or
        // deduped into one entry — "is kitab ke notes" returns ALL of
        // them. The same-volume dedup below therefore runs ONLY on the
        // book list (volumes); a non-book list passes through whole.
        // Dedup also runs BEFORE the first-N take, so "pehli 3 jild"
        // still returns 3 volumes even when one volume was seeded twice.
        val deduped = if (volumes.isNotEmpty()) sorted.distinctBy { bookDedupKey(it) } else sorted
        return if (firstN != null && firstN > 0) deduped.take(firstN) else deduped
    }

    // Fix 270: volume number from the volume field ("جلد 1") or the
    // title ("Bahar-e-Shariat jild-1"). Latin + Urdu digits. Null when
    // the entry carries no volume number.
    // Fix 277 (B-NEW-3): a bare-digits volume field ("1") is accepted
    // before the jild/vol regex — the regex needs a prefix, so "1"
    // never matched and every unnumbered volume sorted as unnumbered
    // (Int.MAX_VALUE), putting jild-10 before jild-2.
    internal fun volumeNumber(entry: BookEntry): Int? {
        // Round 35 Area C (F4): a combined field/title is
        // no single volume — never its first number, and
        // never a title number standing in for it.
        if (combinedBookVolumeNumbers(entry.volume)
                .isNotEmpty()
        ) return null
        // Round 36 Area C (C2): an unsafe combined field
        // ("3/1001", "جلد 3-5/7") is no single volume
        // and blocks the title number, like a safe
        // combined field. The all-equal field ("3/3")
        // is that single volume (bounded below).
        if (isCombinedLikeBookVolume(entry.volume) &&
            boundedBookVolumeNumber(entry.volume) == null
        ) return null
        // Round 40 Area C (NEW10): an ordinal-pair
        // field is combined, never its first ordinal.
        if (ordinalPairBookVolumeNumbers(entry.volume)
                .isNotEmpty()
        ) return null
        // Round 14 Area C (P3-5): bounded on sort too — a stored
        // "-5" sorted before jild 1 and "999999999999" displayed
        // raw; both now read as unnumbered (last).
        boundedBookVolumeNumber(entry.volume)?.let { return it }
        if (!entry.volume.isNullOrBlank()) {
            // A present-but-invalid numeric volume must not fall
            // through to a title number it does not carry.
            // Round 31 Area C (P4): judge the DIGIT-
            // NORMALIZED whole — "2.5" (fractional),
            // "۹۹۹۹" / "９９９９" (out of range, non-ASCII
            // digits) slipped past toLongOrNull/prefix and
            // fell through to a title volume. A prefix
            // word with NO number ("Jild Awwal") is a
            // label like "Hissa Awwal" and falls back to
            // the title instead of blocking it.
            val normalizedVolume =
                normalizeVolumeDigits(entry.volume.trim())
            val invalidNumeric =
                normalizedVolume.matches(Regex("-?\\d+(\\.\\d+)?")) ||
                    // Round 32 Area C (P3-1): حصہ/hissa/part
                    // guard like jild — "حصہ ۹۹۹۹" is an
                    // invalid numeric volume, never a label
                    // that falls through to a title number.
                    // Round 35 Area C (F3): المجلد/الجزء
                    // guard like جلد.
                    // Round 39 Area C (F6): the نمبر/paren
                    // gap guards too — "جلد نمبر 9999" /
                    // "جلد (9999)" fell through to a title
                    // number its field never carried.
                    Regex(
                        "(?i)($BOOK_VOLUME_WORD_PATTERN)" +
                            "$BOOK_VOLUME_WORD_NUMBER_GAP" +
                            "\\(?\\s*-?\\d"
                    ).containsMatchIn(normalizedVolume)
            if (invalidNumeric) return null
        }
        // Round 30 Area C (P3): a non-numeric volume LABEL
        // ("Hissa Awwal") blocked the title parse — text
        // was the label, so a title "… Jild 2" was never
        // read and the entry sorted/filtered unnumbered.
        // The volume field has already had its chance
        // above (bare/prefixed via boundedBookVolumeNumber,
        // invalid-numeric refused); a label that yields no
        // number falls back to the title. Shared digit
        // fold too — the local map was fullwidth-blind
        // ("Jild ２" in a title read unnumbered).
        // Round 35 Area C (F4): a combined title phrase
        // ("… جلد 3/4") is no single volume either.
        if (titleCombinedBookVolumeNumbers(entry.title)
                .isNotEmpty()
        ) return null
        // Round 36 Area C (C2): an unsafe combined title
        // phrase ("… جلد 3-5/7") is no single volume —
        // the prefix capture below must not take its
        // first number. The all-equal title phrase
        // ("… جلد 3/3") falls through and reads 3.
        if (titleHasCombinedLikeBookVolume(entry.title) &&
            titleUnsafeCombinedKey(entry.title) != null
        ) return null
        // Round 40 Area C (NEW10): an ordinal-pair
        // title (خلاصۃالنحو حصہ اول و دوم) is
        // combined, never volume 1.
        if (ordinalPairBookVolumeNumbers(entry.title)
                .isNotEmpty()
        ) return null
        val normalized = normalizeVolumeDigits(entry.title)
        // Round 28 Area C (P3): a title "… Jild 2.5" must not
        // sort as Jild 2 either — capture the decimal whole
        // and accept only an integral volume, exactly like
        // boundedBookVolumeNumber judges the volume field.
        // Round 32 Area C (P3-1): a title "… حصہ 18" /
        // "… Part 2" carries its volume like "… Jild 2".
        // Round 35 Area C (F3): a title المجلد 2 / الجزء 2
        // carries its volume like جلد 2.
        // Round 39 Area C (F6): title twins of the
        // query forms — جلد (2) / جلد نمبر 2 /
        // "jild number 2" word-first, and the reversed
        // "(2) جلد" / "2: jild" / "2 جلد" (a reversed
        // single title read unnumbered while its
        // combined twin parsed). Singular + tail
        // guard on the reversed side, as in the query.
        // Round 62-64 root fix: exponent-tail
        // guard on every capture, as in the
        // query (title jild 2ⓠ0 is no volume 2).
        val match = Regex(
            "(?i)($BOOK_VOLUME_WORD_PATTERN)" +
                "$BOOK_VOLUME_WORD_NUMBER_GAP\\(?\\s*" +
                "(-?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)" +
                BOOK_VOLUME_EXPONENT_TAIL_GUARD
        ).find(normalized)
            // Round 54 Area C (F8): spaced
            // minus signs the reversed title
            // form like the query form.
            ?: Regex(
                "(?i)\\(\\s*(-\\s*\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?|\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)" +
                    BOOK_VOLUME_EXPONENT_TAIL_GUARD +
                    "\\s*\\)" +
                    "[\\s\\-_:]*" +
                    "(?:$BOOK_VOLUME_REVERSED_SINGULAR_PATTERN)" +
                    "(?![a-z\\u0600-\\u06FF])"
            ).find(normalized)
            ?: Regex(
                "(?i)" + BOOK_VOLUME_CAPTURE_LOOKBEHIND + "(-\\s*\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?|\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)" +
                    BOOK_VOLUME_EXPONENT_TAIL_GUARD +
                    "[\\s\\-_:]+" +
                    "(?:$BOOK_VOLUME_REVERSED_SINGULAR_PATTERN)" +
                    "(?![a-z\\u0600-\\u06FF])"
            ).find(normalized)
        val prefixed = match?.groupValues?.getOrNull(2)
            ?.takeIf { group ->
                group.any { it.isDigit() }
            } ?: match?.groupValues?.getOrNull(1)
        val compactPrefixed = prefixed?.filter {
            !it.isWhitespace()
        }
        val number = compactPrefixed?.toLongOrNull()
            ?: compactPrefixed?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it == it.toLong().toDouble() }
            ?.toLong()
        // Round 33 Area C (P4-1): a title ordinal volume
        // ("رسائل رضویہ جلد دوم" with no volume field)
        // parses like its digits; a numeric title volume
        // above still wins ("جلد-1 (حصہ دوم)" is 1).
        return number
            ?.takeIf { it in 1L..MAX_BOOK_VOLUME.toLong() }?.toInt()
            // Round 37 Area C (F5): an all-equal
            // combined title phrase is that single
            // volume in either order — "کتاب 3/3 جلد"
            // read null (the prefix capture needs the
            // word first) while "کتاب جلد 3/3" read 3.
            // Safe/unsafe combined bodies bound to
            // null here, exactly as above; a real
            // prefix number still wins first.
            ?: boundedBookVolumeNumber(
                combinedLikePhraseBody(entry.title)
            )
            ?: ordinalBookVolumeNumber(entry.title)
    }

    // Round 35 Area C (F4): every volume this entry
    // carries — the single volume, or a combined
    // field/title's numbers. The filter and the set
    // sort judge this, so a 3/4 row is kept by jild 3
    // AND jild 4 and sorts at 3, while volumeNumber
    // above still refuses to call it one volume. An
    // invalid-numeric field blocks the title combined
    // phrase exactly as it blocks a title number.
    internal fun volumeNumbers(entry: BookEntry): Set<Int> {
        val fieldCombined =
            combinedBookVolumeNumbers(entry.volume)
        if (fieldCombined.isNotEmpty()) return fieldCombined
        // Round 40 Area C (NEW10): ordinal pair, field
        // first then title — a حصہ دوم filter keeps
        // the اول و دوم row.
        val fieldPair =
            ordinalPairBookVolumeNumbers(entry.volume)
        if (fieldPair.isNotEmpty()) return fieldPair
        volumeNumber(entry)?.let { return setOf(it) }
        val field = entry.volume?.trim().orEmpty()
        if (field.isNotEmpty()) {
            val normalizedField = normalizeVolumeDigits(field)
            val blocksTitle =
                // Round 36 Area C (C2): an unsafe
                // combined field blocks the title
                // combined phrase like any invalid
                // numeric field.
                isCombinedLikeBookVolume(field) ||
                normalizedField.matches(
                    Regex("-?\\d+(\\.\\d+)?")
                ) || Regex(
                    "(?i)($BOOK_VOLUME_WORD_PATTERN)" +
                        "$BOOK_VOLUME_WORD_NUMBER_GAP" +
                        "\\(?\\s*-?\\d"
                ).containsMatchIn(normalizedField)
            if (blocksTitle) return emptySet()
        }
        return titleCombinedBookVolumeNumbers(entry.title)
            .ifEmpty {
                ordinalPairBookVolumeNumbers(entry.title)
            }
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
        val config = runCatchingCancellable { QaConfigStore.fetch(context) }.getOrDefault(QaConfig(aiEnabled = false))
        // Fix 301 Stage 2a (weak result): the background step the dialog
        // runs when Stage 1 was not decisive (aiFindable). AI understands
        // the query (any of the three scripts) → search terms → a SECOND
        // keyword pass (same scorer + filters, Fix 300's union fetch
        // inside keywordPass). A decisive second pass replaces the list;
        // otherwise its entries join the pool for the normal rerank
        // below. Any failure keeps today's behaviour.
        if (GeminiBookSuggest.isAvailable() && config.aiEnabled) {
            val found = runCatchingCancellable {
                GeminiBookSuggest.understandQuery(
                    query,
                    entries.map { it.id to it.title },
                    config.aiAskFindInstruction
                )
            }.getOrNull()
            if (found != null && found.terms.isNotEmpty()) {
                val requested = requestedType(query)
                val second = runCatchingCancellable {
                    keywordPass(
                        query,
                        tokenize(found.terms.joinToString(" ")),
                        parseSmartFilters(query, requested),
                        requested,
                        isSetRequest(query),
                        firstVolumesCount(query),
                        MAX_RESULTS
                    )
                }.getOrNull()
                if (second != null && second.entries.isNotEmpty()) {
                    if (second.decisive) return second.entries
                    val pool = (second.entries + entries).distinctBy { it.id }.take(MAX_SET_RESULTS)
                    if (pool.size >= 2) {
                        return rerankWithInstruction(query, pool, config, config.aiBookRerankInstruction)
                    }
                    return pool
                }
            }
        }
        return rerankWithInstruction(query, entries, config, config.aiBookRerankInstruction)
    }

    // Fix 294 (Book Finder topic button, owner 4 Dec 2026): "Is mauzu
    // par mazeed" for books — the same idea as the Ask topic button
    // (Fix 293). Tapping it under a book shows every book on that
    // book's topic (all Seerat books for a Seerat book, all Sharh books
    // of one base book for a Sharh, ...). It reuses the keyword search
    // with the topic as the query (limit 30, same ranking), so it works
    // on TODAY's data with no backfill — the topic comes from the
    // book's `topic` field when filled, otherwise from its first two
    // title words (topicQueryFor below). The Gemini-miss path still
    // applies when the keyword search finds nothing for the topic.
    suspend fun getBooksByTopic(topic: String, isOnline: Boolean = true): BookSearchOutcome {
        if (topic.isBlank()) return BookSearchOutcome()
        // Fix 295: no filter parsing on a topic string — it is a
        // subject, not a user query (see applyFilters above).
        // Fix 303 (offline rule): Topic is a Room query and works
        // offline; only the Gemini-miss path needs the flag.
        return searchKeywordUncached(topic, MAX_TOPIC_RESULTS, applyFilters = false, isOnline = isOnline)
    }

    // Fix 294: the topic of a book, as a search query. The stored
    // `topic` field wins once the backfill lands; until then the first
    // two title words are the topic — tokenize() drops stopwords, so
    // "jild", "kitab", "pdf" never reach the query: "سیرت مصطفی" for a
    // Seerat book, "بہار شریعت" for Bahar-e-Shariat, "شرح جامع" for a
    // Sharh of Jami. A book whose title tokenizes to nothing has no
    // topic — the caller must not open the topic view for it.
    fun topicQueryFor(entry: BookEntry): String {
        if (entry.topic.isNotBlank()) return entry.topic
        return tokenize(entry.title).take(2).joinToString(" ")
    }

    // Fix 294: topic rerank — orders a topic's books best-first. Same
    // shape as rerankBooks, but the instruction is the TOPIC one (the
    // owner ordered the AI guided properly): rank first the books whose
    // SUBJECT is the topic; a book that merely mentions the topic word
    // in passing ranks last; books on a different topic are left out.
    // The instruction comes from qa_config (aiBookTopicInstruction)
    // when present, so the owner tunes it with no app update — the
    // built-in default in QaConfig applies otherwise.
    suspend fun rerankTopicBooks(topic: String, entries: List<BookEntry>): List<BookEntry> {
        val config = runCatchingCancellable { QaConfigStore.fetch(context) }.getOrDefault(QaConfig(aiEnabled = false))
        return rerankWithInstruction(topic, entries, config, config.aiBookTopicInstruction)
    }

    // Shared rerank body for rerankBooks / rerankTopicBooks — the only
    // difference is which qa_config instruction orders the items.
    private suspend fun rerankWithInstruction(
        query: String,
        entries: List<BookEntry>,
        config: QaConfig,
        instruction: String
    ): List<BookEntry> {
        if (entries.size < 2 || !GeminiBookSuggest.isAvailable()) return entries
        if (!config.aiEnabled) return entries
        // Fix 295 (owner 4 Dec 2026 — "AI ko saara kuch samjha do"):
        // the rerank items are (id, title) — Gemini cannot see which
        // books are boys' and which are girls', so the audience rule in
        // the instruction could not be followed. When the request asks
        // for one audience, tag every item that carries one, so the
        // rule CAN be followed. With no audience asked, titles pass
        // through exactly as before. Only IDs come back, so the display
        // never shows the tag. (The guarantee itself is the hard
        // audience filter in BookRepository — the rerank is a second
        // layer, and the suggest-titles path follows the same
        // instruction from the query text.)
        val askedAudience = parseAudience(query)
        val items = entries.map { entry ->
            val tag = if (askedAudience != null && entry.audience != null) {
                " (${entry.audience})"
            } else ""
            entry.id to entry.title + tag
        }
        val orderedIds = GeminiBookSuggest.rerankIds(
            query,
            items,
            instruction
        )
        if (orderedIds.isEmpty()) return entries
        val byId = entries.associateBy { it.id }
        val ranked = orderedIds.mapNotNull { byId[it] }
        if (ranked.isEmpty()) return entries
        val leftOut = entries.filter { it.id !in orderedIds.toSet() }
        return ranked + leftOut
    }

    // Fix 303 (local search): the scorer now runs over BookEntry
    // lists from Room (LocalBookEntity.toBookEntry() carries the
    // doc→entry mapping — same download-link rule as before, Fix
    // 252/277/282). The filter + match + sort below are unchanged.
    // Fix 306 (exact book first, owner 5 Dec 2026): the keyword
    // count alone cannot tell "Hidayah" (the Fiqh book) from
    // "Hidayat-un-Nahw" (a different book whose keywords carry the
    // same "hidayah" transliteration) — both match one token. The
    // tie-break is the name: the named book's own name has no extra
    // content words beyond the query ("نوٹس ہدایہ" = 1 word), while
    // a different book's name carries extra words ("ہدایۃ النحو" =
    // 2). Fewer name words = more exact. Type words (notes/paper/
    // sharh), darja words, audience words, volume words and digits
    // never count as name words.
    // Cluster C (R41): (content words, type
    // words) of the effective name. Type words
    // never count as content (Fix 306 above),
    // but they are not free either: "Bahar
    // Shariat Guidebook" tied the exact
    // "Bahar-e-Shariat" / "Bahar Shariat
    // Mukammal Set" at 2 content words and
    // stable sort kept the guidebook first.
    // Izafat (e/و) and set want-words
    // (mukammal/set/poori/all) carry no
    // penalty at all; a type word in the
    // name is the secondary tie-break, so
    // the plain exact name wins. A
    // requested type still wins first in
    // scoreEntries, before either count.
    private fun nameWordCounts(
        entry: BookEntry
    ): Pair<Int, Int> {
        // Round 42 Area C (F9): generic bookName
        // ("Books"/"Book"/"Kitab"/کتاب, 28 shipped
        // rows) is absent — fall back to the title;
        // a name with no content words never wins
        // the tie-break with zero. Only izafat
        // single letters (e/و) drop; other single
        // letters are real title words.
        fun countsOf(name: String): Pair<Int, Int> {
            val words =
                stripArabicDiacritics(
                    name.lowercase(Locale.ROOT)
                ).split(Regex("[^\\p{L}\\p{N}]+"))
                    .filter { it.isNotEmpty() }
                    .distinct()
            val content = words.count {
                it !in TYPE_WORDS &&
                    it !in AUDIENCE_WORDS &&
                    it !in DARJA_TOKEN_WORDS &&
                    it !in STOPWORDS &&
                    it !in setOf("e", "و") &&
                    it !in SET_FETCH_WANT_WORDS &&
                    it !in BOOK_VOLUME_ORDINAL_WORD_SET &&
                    it !in VOLUME_NOUNS &&
                    it !in setOf(
                        "الاول", "الثانی", "الثالث",
                        "الرابع", "الخامس", "السادس",
                        "السابع", "الثامن", "التاسع",
                        "العاشر"
                    ) &&
                    it.none { ch -> ch.isDigit() }
            }
            val typeWords = words.count {
                it in TYPE_WORDS
            }
            return content to typeWords
        }
        val generic = setOf(
            "books", "book", "kitab", "kitaab", "کتاب"
        )
        val bookName = entry.bookName.trim()
        val fromBookName = if (
            stripArabicDiacritics(bookName.lowercase(Locale.ROOT))
                in generic
        ) 0 to 0 else countsOf(bookName)
        val counts = if (fromBookName.first > 0) {
            fromBookName
        } else countsOf(entry.title)
        return (if (counts.first > 0) {
            counts.first
        } else 999) to counts.second
    }

    // Cluster A fix (fix322 volumes buried): title
    // content-word count breaks the name tie
    // (volume title 2-3 vs excerpt chapter >=4).
    private fun titleWordCount(entry: BookEntry): Int {
        val count = nameWordCounts(
            entry.copy(bookName = entry.title)
        ).first
        return if (count > 0 && count != 999) count else 999
    }

    internal fun scoreEntries(
        entries: List<BookEntry>,
        tokens: List<String>,
        requested: String?
    ): List<Pair<BookEntry, Int>> {
        return entries.mapNotNull { entry ->
            // Fix 252: a valid link depends on the source — a Dawat-e-Islami
            // book needs its downloadUrl, a Drive book needs its driveUrl.
            // Cluster C (R42): a Drive book's
            // downloadUrl counts too — the UI
            // opens downloadUrl, and
            // toBookEntry() synthesises it
            // from the stored driveUrl's file
            // id (or the doc id) even when
            // driveUrl itself is blank. The
            // scorer demanded driveUrl alone,
            // so a blank-driveUrl row the
            // audience-darja stage had
            // correctly fetched (boys rows
            // behind 40 girls rows) scored
            // zero and the search answered
            // empty. DI still needs its own
            // downloadUrl: a stray driveUrl
            // there opens nothing.
            val hasLink = if (entry.source == "dawateislami") {
                entry.downloadUrl.isNotEmpty()
            } else {
                entry.driveUrl.isNotEmpty() ||
                    entry.downloadUrl.isNotEmpty()
            }
            if (!entry.active || entry.title.isEmpty() || !hasLink) {
                return@mapNotNull null
            }
            // Round 14 Area C (P2-2): normalize keywords AND
            // tokens on read — " Hidayah " never equalled the
            // lowercase token, duplicates inflated the count,
            // and an empty keyword/token prefix-matches
            // everything (startsWith("") is always true).
            val cleanTokens = normalizeKeywords(tokens)
            // Round 20 Area C (P3-4): a glued Urdu-year
            // keyword (پیپر2023) scores as its parts — the
            // fetch text now carries the parts (keywordsToText),
            // but the scorer still judged the glued whole, so
            // a bare "2023" query fetched the row and then
            // scored it zero (digit tokens never prefix-match).
            // Parts replace the whole, distinct, so one glued
            // keyword counts exactly like the same two
            // keywords stored separately.
            // Round 21 Area C (P3-2): words split on
            // non-letter/digit, like normSingles — the
            // whitespace-only split left "(پیپر2023)" /
            // "پیپر2023،" punctuated, the anchored glued-year
            // rule never matched, and the scorer judged the
            // punctuated whole zero even after the fetch
            // text carried the parts. (normalizeKeywords
            // folds airaab first, so no shattering.)
            // Round 22 Area C (P3): separator-joined years
            // score as parts too (پیپر-2023 / پیپر،2023 /
            // (پیپر)2023 / پیپر_2023 judged zero before,
            // while containsCalendarYear accepted them) —
            // the one calendarYearKeywordParts rule the
            // fetch text uses. A space-joined year phrase
            // ("قطبی پیپر 2023") scores its parts as well,
            // so the same phrase counts the same however
            // it was joined (glued / separator / space);
            // a keyword with no year word (faizan-e-madina,
            // a plain phrase) scores exactly as before.
            val matched = normalizeKeywords(entry.keywords)
                .flatMap { kw ->
                    calendarYearKeywordParts(kw) ?: listOf(kw)
                }
                .distinct()
                .count { kw ->
                    cleanTokens.any { tok -> bookKeywordMatches(kw, tok) }
                }
            if (matched <= 0) return@mapNotNull null
            entry to matched
        }.sortedWith(
            // Fix 252: best match first — a requested type (sharh/notes
            // asked) still wins, then matched keywords decide, then the
            // plain type order breaks ties. (Before: type rank decided
            // first, so a 1-keyword match could outrank the right book.)
            // Fix 306: the exact book wins the TIE on keyword count —
            // see nameWordCounts above. (Matched count still decides
            // first: a 1-word name matching half the query must never
            // outrank the full book matching all of it.)
            compareBy<Pair<BookEntry, Int>> { (entry, _) ->
                if (requested != null && entry.type == requested) 0 else 1
            }
                .thenByDescending { (_, matched) -> matched }
                .thenBy { (entry, _) ->
                    nameWordCounts(entry).first
                }
                // Cluster C (R41): type words
                // in the name break the
                // content-word tie (guidebook
                // extra vs plain exact name).
                .thenBy { (entry, _) ->
                    nameWordCounts(entry).second
                }
                .thenBy { (entry, _) -> titleWordCount(entry) }
                .thenBy { (entry, _) -> typeRank(entry.type, requested) }
        )
    }
}
