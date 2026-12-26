package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Transaction
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import com.example.qa.BookRepository

// Round 36 Area C (C1): every TRIM below carries an
// explicit char set. SQLite's bare TRIM removes ONLY
// spaces, while the Kotlin side trims all whitespace
// — a stored "\tDurood\n" category passed every
// Kotlin compare yet missed getByCategory, so the
// starter import's preserve read never saw it and
// replaceAll wiped it. Same for type/darja/bookName
// identity compares.
// Round 37 Area C (F6): the set is the WHOLE Kotlin
// Char.isWhitespace set (Java isWhitespace +
// isSpaceChar: tab/LF/VT/FF/CR, FS/GS/RS/US, space,
// NBSP, U+1680, U+2000-U+200A, U+2028/U+2029,
// U+202F, U+205F, U+3000), not just tab/LF/CR/space
// — a VT/FF/NBSP/U+2028/U+3000-padded category
// passed Kotlin trim() yet still missed the DAO
// TRIM and was wiped by replaceAll; a padded type
// missed getByType the same way.
//
// Fix 303 (local search): the Room side of Book Finder + Ask. The
// keyword fetch is a whole-word LIKE over the space-padded keyword
// text — the Room equivalent of Firestore's array-contains-any
// (whole-value equality, never substring). Tokens come from the
// repositories' own tokenize(), already lowercased and split on
// non-letters/digits, so they can never carry a LIKE wildcard
// ('%' / '_'). The fetch returns candidates only — the scorers in
// BookRepository / QaRepository still rank in code, exactly as they
// did on Firestore snapshots.

fun buildTokenQuery(
    table: String,
    column: String,
    tokens: List<String>,
    limit: Int,
    // Fix 322 Step 10: two-stage fetch — the exact pass matches ALL
    // tokens (AND), so the exact book/answer reaches the scorer instead
    // of being crowded out of the LIMIT by single-token matches in file
    // order. The OR fill (matchAll=false, the old behaviour) runs second.
    matchAll: Boolean = false,
    // Round 3 Area C: stage-1 ids excluded from the OR fill.
    // Without this the fill's LIMIT (MAX - stage1.size) was spent
    // re-fetching stage-1 rows in file order, distinctBy dropped
    // them, and the fill added few or no new candidates.
    excludeIds: List<String> = emptyList()
): SupportSQLiteQuery {
    // Empty token list must return nothing (never "all rows") — the
    // callers fall back to the raw tokens first (same guard as the
    // Firestore branch), so this is a belt-and-braces check.
    if (tokens.isEmpty()) {
        return SimpleSQLiteQuery("SELECT * FROM $table WHERE 1 = 0 LIMIT 0")
    }
    val where = tokens.joinToString(if (matchAll) " AND " else " OR ") { "$column LIKE ?" }
    val args = tokens.map { "% $it %" }.toMutableList<Any>()
    val excludeClause = if (excludeIds.isEmpty()) "" else {
        args.addAll(excludeIds)
        " AND id NOT IN (${excludeIds.joinToString(",") { "?" }})"
    }
    args.add(limit)
    return SimpleSQLiteQuery(
        "SELECT * FROM $table WHERE ($where)$excludeClause LIMIT ?",
        args.toTypedArray()
    )
}

// Fix 306 (exact search, owner 5 Dec 2026): the type-scoped twin of
// buildTokenQuery — when the query asks for one hard type (past
// paper / notes / sharh), the fetch is scoped to that type, so the
// other types can no longer crowd the wanted type out of the LIMIT
// (a "fiqh past paper" fetch used to return 30 Fiqh notes/books and
// zero past papers, because the LIMIT fills in row order). Same
// whole-word LIKE, same limit — only the type gate is added.
fun buildTokenQueryForType(
    table: String,
    column: String,
    type: String,
    tokens: List<String>,
    limit: Int,
    // Fix 322 Step 10: same ALL-tokens exact pass as buildTokenQuery.
    matchAll: Boolean = false,
    // Round 3 Area C: stage-1 exclusion, as buildTokenQuery.
    excludeIds: List<String> = emptyList()
): SupportSQLiteQuery {
    if (tokens.isEmpty()) {
        return SimpleSQLiteQuery("SELECT * FROM $table WHERE 1 = 0 LIMIT 0")
    }
    val where = tokens.joinToString(if (matchAll) " AND " else " OR ") { "$column LIKE ?" }
    val args = mutableListOf<Any>(type)
    args.addAll(tokens.map { "% $it %" })
    val excludeClause = if (excludeIds.isEmpty()) "" else {
        args.addAll(excludeIds)
        " AND id NOT IN (${excludeIds.joinToString(",") { "?" }})"
    }
    args.add(limit)
    return SimpleSQLiteQuery(
        "SELECT * FROM $table WHERE LOWER(TRIM(type, char(9,10,11,12,13,28,29,30,31,32,160,5760,8192,8193,8194,8195,8196,8197,8198,8199,8200,8201,8202,8232,8233,8239,8287,12288,173,8203,8204,8205,8288,65279))) = ? AND ($where)$excludeClause LIMIT ?",
        args.toTypedArray()
    )
}

// Durood in Ask (owner order 12 Dec 2026): the category-scoped twin
// of buildTokenQuery — the 136 durood rows sit AFTER the 2,220
// starter Q&As in row order, so a common token skeleton ("zm" from
// azeemiya/azam, inside starter phrase keywords) fills the LIMIT 30
// before any durood row is fetched and the durood never reaches the
// scorer. QaRepository merges this AND fetch (category = "Durood")
// after the normal two-stage fetch; ranking is unchanged.
fun buildTokenQueryForCategory(
    table: String,
    column: String,
    category: String,
    tokens: List<String>,
    limit: Int,
    // AND by default; the OR form fills when the AND pass is short
    // (a filler word like "wala" in "shifa wala durood" must not
    // keep Durood-e-Shifa out of the fetch).
    matchAll: Boolean = true,
    // Round 3 Area C: stage-1 exclusion, as buildTokenQuery.
    excludeIds: List<String> = emptyList()
): SupportSQLiteQuery {
    if (tokens.isEmpty()) {
        return SimpleSQLiteQuery("SELECT * FROM $table WHERE 1 = 0 LIMIT 0")
    }
    val where = tokens.joinToString(if (matchAll) " AND " else " OR ") { "$column LIKE ?" }
    val args = mutableListOf<Any>(category)
    args.addAll(tokens.map { "% $it %" })
    val excludeClause = if (excludeIds.isEmpty()) "" else {
        args.addAll(excludeIds)
        " AND id NOT IN (${excludeIds.joinToString(",") { "?" }})"
    }
    args.add(limit)
    return SimpleSQLiteQuery(
        "SELECT * FROM $table WHERE LOWER(TRIM(category, char(9,10,11,12,13,28,29,30,31,32,160,5760,8192,8193,8194,8195,8196,8197,8198,8199,8200,8201,8202,8232,8233,8239,8287,12288,173,8203,8204,8205,8288,65279))) = LOWER(TRIM(?, char(9,10,11,12,13,28,29,30,31,32,160,5760,8192,8193,8194,8195,8196,8197,8198,8199,8200,8201,8202,8232,8233,8239,8287,12288,173,8203,8204,8205,8288,65279))) AND ($where)$excludeClause LIMIT ?",
        args.toTypedArray()
    )
}

/**
 * Round 42 Area C (F1): audience-scoped darja
 * fetch. The darja equality cap filled with the
 * majority audience (عالمیہ دوم: 347 girls rows
 * crowded out 15 boys rows) and the keyword union
 * carried only the typed synonym, which shipped
 * keywords may not contain at all. This stage
 * scopes by the stored audience (requested +
 * students/general) OR a blank audience whose
 * keywords carry ANY recognised synonym.
 */
fun buildAudienceDarjaQuery(
    darja: String,
    type: String?,
    audience: String,
    synonyms: List<String>,
    limit: Int
): SupportSQLiteQuery {
    val trimChars =
        "char(9,10,11,12,13,28,29,30,31,32,160,5760," +
            "8192,8193,8194,8195,8196,8197,8198,8199," +
            "8200,8201,8202,8232,8233,8239,8287,12288,173,8203,8204,8205,8288,65279)"
    val args = mutableListOf<Any>(darja)
    val typeClause = if (type == null) "" else {
        args.add(type)
        " AND LOWER(TRIM(type, $trimChars)) = ?"
    }
    args.add(audience)
    // Round 47 Area C: every canonical form
    // matchesFilters accepts must reach this
    // fetch — separator compounds (general
    // girls / general-girls / general /
    // girls / student/girls /
    // everybody/girls), the natural both-forms
    // (both students only, general audience,
    // all students, everyone welcome),
    // boys/girls compounds, and a stored
    // Urdu/Roman synonym audience (طالبات,
    // talibat).
    // Round 48 Area C: the fetch is BROADER
    // and bounded, judged exactly after. The
    // old token norm folded a finite separator
    // list in SQL and missed the backslash /
    // quote / equals / tilde / fullwidth-
    // solidus / em-space separators, and every
    // mark stripArabicDiacritics folds inside
    // a synonym (airaab طَالِبَات, ZWNJ
    // طالب‌ات, supplementary tag chars,
    // variation selectors) — canonical and
    // matchesFilters accepted those rows, the
    // DAO never fetched them. Folding the
    // whole separator/mark class in SQL needs
    // hundreds of nested REPLACE calls and
    // SQLite's parser stack overflows long
    // before that, so each both-word / gender
    // / synonym instead fetches by a
    // wildcard-SEQUENCE pattern (its letters
    // in order, anything between): any
    // separator or mark interleaving reaches
    // the fetch, and the exact canonical
    // judge after the fetch (the caller's
    // filter-then-limit) decides. Over-fetch
    // (general knowledge, طالب inside
    // طالبات) is bounded by the caller's
    // fetch limit and filtered out there,
    // never shown. Urdu variant letters
    // (ہ/ی/ک/ا and kin, folded by the shared
    // judge) wildcard in the pattern so an
    // Arabic-typed stored form reaches too;
    // Latin words also fetch their fullwidth
    // spelling.
    // Round 49 Area C: ONE GLOB pattern per
    // word, character classes carrying every
    // spelling the shared fold unifies. The
    // LIKE patterns missed the forms SQLite
    // LOWER cannot fold (it is ASCII-only):
    // fullwidth UPPER (ＧＩＲＬＳ / ＧＥＮＥＲＡＬ —
    // only the fullwidth-lower pattern
    // existed), accented Latin (gïrls, bóys,
    // talibāt, général — the fold strips the
    // accent, the literal pattern never met
    // it), and ؤ for و (خؤاتین / بؤائز — ؤ
    // folds to و, the pattern demanded a
    // literal و). A class per letter is
    // bounded (one pattern, however many
    // accents the stored form carries) and
    // tighter than wildcarding the letter.
    // GLOB classes hold no '-' / ']' / '[' /
    // leading '^', so no range or negation
    // can form; folded letters/digits only,
    // so no '*' / '?' can leak in either.
    fun foldedWord(word: String): String =
        stripArabicDiacritics(
            word.lowercase(java.util.Locale.ROOT)
        ).filter { it.isLetterOrDigit() }
    // Accent twins of the shared fold's
    // Latin table (stripArabicDiacritics),
    // both cases — LOWER folds neither.
    val accents = mapOf(
        'a' to "āáàâäãåĀÁÀÂÄÃÅ",
        'e' to "ēéèêëĒÉÈÊË",
        'i' to "īíìîïĪÍÌÎÏı",
        'o' to "ōóòôöõŌÓÒÔÖÕ",
        'u' to "ūúùûüŪÚÙÛÜ",
        's' to "ṣṢşŞ",
        't' to "ṭṬ",
        'd' to "ḍḌ",
        'h' to "ḥḤ",
        'z' to "ẓẒ",
        'n' to "ñÑ",
        'c' to "çÇ",
        'g' to "ğĞ"
    )
    val variantLetters = "ہیےکاآأإٱئ"
    fun letterPattern(c: Char): String = when {
        c in variantLetters -> "*"
        // ؤ / ٶ fold to و.
        c == 'و' -> "[وؤٶ]"
        c in 'a'..'z' -> "[" + c +
            ('A' + (c - 'a')) +
            ('\uFF41' + (c - 'a')) +
            ('\uFF21' + (c - 'a')) +
            accents[c].orEmpty() + "]"
        c in '0'..'9' -> "[" + c +
            ('\uFF10' + (c - '0')) +
            ('\u06F0' + (c - '0')) +
            ('\u0660' + (c - '0')) + "]"
        else -> c.toString()
    }
    fun sequencePattern(word: String): String? {
        val folded = foldedWord(word)
        if (folded.isEmpty()) return null
        return "*" + folded.map { c ->
            letterPattern(c)
        }.joinToString("*") + "*"
    }
    // Cluster C (R56/R58-R61): the same
    // letter sequence ANCHORED to the
    // whole stored audience — no leading
    // / trailing wildcard. "taalibain"
    // anchored-matches the boys word
    // taalibain itself, while the girls
    // word طالبات never anchored-matches
    // the boys word طالب (it ends ت,
    // the pattern ends ب), so a genuine
    // girls row is not read as boys.
    fun anchoredSequencePattern(
        word: String
    ): String? {
        val folded = foldedWord(word)
        if (folded.isEmpty()) return null
        return folded.map { c ->
            // A variant letter is a CLASS
            // here, never the sequence
            // pattern's bare '*': طلبہ
            // anchored as ط*ل*ب** matched
            // the genuine girls audience
            // طَالِبَات whole (the trailing
            // '*' swallowed ات), and بچے
            // likewise matched بچیاں. The
            // class carries every spelling
            // the shared fold unifies to
            // that letter.
            when (c) {
                'ہ' -> "[\u06C1\u0647\u0629" +
                    "\u06C3\u06C2\u06C0]"
                'ی' -> "[\u06CC\u064A\u0649\u0677]"
                'ے' -> "[\u06D2\u06D3]"
                'ک' -> "[\u06A9\u0643]"
                'ا' -> "[\u0627\u0622\u0623\u0625" +
                    "\u0671\u0626\u0678\u0675" +
                    "\u0672\u0673]"
                else -> letterPattern(c)
            }
        }.joinToString("*")
    }
    fun sequenceClause(words: List<String>): String {
        val clauses = mutableListOf<String>()
        for (word in words) {
            val pattern = sequencePattern(word)
                ?: continue
            args.add(pattern)
            clauses += "LOWER(audience) GLOB ?"
        }
        return if (clauses.isEmpty()) {
            "1 = 0"
        } else {
            clauses.joinToString(" OR ")
        }
    }
    val bothClause = sequenceClause(
        listOf(
            "general", "students", "student", "all",
            "everyone", "everybody", "both",
            // Round 49 Area C: the natural
            // both-forms canonicalAudienceValue
            // now accepts must reach the fetch
            // (mixed audience, every/any
            // gender, public/open audience,
            // sab/tamam/سب/تمام ke liye).
            "mixed", "every", "any", "sab",
            "tamam", "public", "open",
            "سب", "تمام",
            // Round 50 Area C (F3): the
            // natural both-forms canonical
            // now accepts must reach the
            // fetch — co-ed/coed (the coed
            // sequence pattern matches the
            // hyphenated spelling too),
            // unisex, gender neutral, har
            // kisi ke liye, aam audience
            // (mixed class rides "mixed").
            "coed", "unisex", "neutral",
            "har", "kisi", "aam",
            "ہر", "کسی", "عام",
            // Round 51 Area C (F2): the new
            // both-forms must reach the fetch
            // too — coeducation(al) (the
            // sequence pattern matches the
            // hyphenated co-educational),
            // anyone/anybody, sabhi ke liye,
            // either gender. mixed-sex rides
            // "mixed", both sexes rides
            // "both", public/sab logon ke
            // liye ride "public"/"sab".
            "coeducation", "coeducational",
            "anyone", "anybody", "sabhi",
            "either",
            // Round 53 Area C (F2): dono /
            // donon ke liye and دونوں کے لیے
            // canonicalise to students — they
            // must reach the fetch too.
            "dono", "donon", "دونوں",
            // Round 54 Area C (F2): donoon /
            // دونو reach the fetch too.
            "donoon", "دونو"
            // Round 52 Area C (F2): either/any/
            // every sex ride either/any/every,
            // co-education rides the coeducation
            // sequence, sab/sabhi/tamam log ride
            // sab/sabhi/tamam, سب لوگ rides سب
            // and ہر کوئی rides ہر — no new
            // pattern needed, the exact judge
            // after the fetch decides.
        )
    )
    val genderClause = sequenceClause(listOf(audience))
    val foldedSynonyms = synonyms.map {
        stripArabicDiacritics(
            it.lowercase(java.util.Locale.ROOT)
        )
    }.distinct()
    val synonymClause = sequenceClause(foldedSynonyms)
    val keywordClause = if (foldedSynonyms.isEmpty()) {
        "1 = 0"
    } else {
        args.addAll(foldedSynonyms.map { "% $it %" })
        foldedSynonyms.joinToString(" OR ") {
            "keywordsText LIKE ?"
        }
    }
    // Cluster C (R56/R58-R61): the
    // subsequence fetch leaked the
    // OPPOSITE gender's exact rows into
    // this fetch — the girls synonym
    // taliba is a subsequence of the
    // boys audience taalibain /
    // taalibaan / talibaan, طالبہ of
    // طالبوں, بچیاں of بچوں — so a
    // girls darja fetch carried boys
    // rows (the exact judge after the
    // fetch dropped them, but they
    // spent the bounded fetch limit
    // and the DAO contract itself was
    // wrong). A SINGLE-TOKEN stored
    // audience that anchored-matches
    // an opposite-gender word and does
    // not exactly name a requested
    // word is not fetched. Everything
    // else keeps the broader fetch
    // exactly as before: separator
    // compounds (boys/girls, general
    // girls), mark-interleaved forms
    // (طالب‌ات, طَالِبَات — the mark is
    // a non-letter, so the single-token
    // guard stands down), both-forms
    // and blank-audience keyword rows
    // all still reach the exact judge.
    // The opposite table is the ONE
    // shared synonym table, read from
    // BookRepository so it cannot drift
    // from parse/filter.
    val oppositeWords = when (
        audience.lowercase(java.util.Locale.ROOT)
    ) {
        "girls" -> BookRepository.BOYS_AUDIENCE_WORDS
        "boys" -> BookRepository.GIRLS_AUDIENCE_WORDS
        else -> emptyList()
    }
    val oppositePatterns = oppositeWords
        .mapNotNull { anchoredSequencePattern(it) }
        .distinct()
    val requestedExact = (
        foldedSynonyms + foldedWord(audience)
        ).filter { it.isNotEmpty() }.distinct()
    val oppositeExclusionClause = if (
        oppositePatterns.isEmpty() ||
        requestedExact.isEmpty()
    ) {
        "1 = 1"
    } else {
        // Single-token guard: no character
        // outside the letter/digit ranges
        // the audience words use (Latin +
        // accents, Arabic-script blocks,
        // fullwidth). A separator or mark
        // anywhere stands the exclusion
        // down (see above).
        args.add(
            "*[^a-zA-Z0-9" +
                "\u00C0-\u024F\u0600-\u06FF" +
                "\u0750-\u077F\u08A0-\u08FF" +
                "\uFB50-\uFDFF\uFE70-\uFEFF" +
                "\uFF10-\uFF19\uFF21-\uFF3A" +
                "\uFF41-\uFF5A]*"
        )
        args.addAll(oppositePatterns)
        args.addAll(requestedExact)
        "NOT (audience IS NOT NULL AND " +
            "TRIM(audience, $trimChars) " +
            "NOT GLOB ? AND (" +
            oppositePatterns.joinToString(" OR ") {
                "LOWER(TRIM(audience, $trimChars))" +
                    " GLOB ?"
            } + ") AND " +
            "LOWER(TRIM(audience, $trimChars)) " +
            "NOT IN (" +
            requestedExact.joinToString(",") { "?" } +
            "))"
    }
    args.add(limit)
    return SimpleSQLiteQuery(
        "SELECT * FROM local_books WHERE " +
            "TRIM(darja, $trimChars) = ?" + typeClause +
            " AND (LOWER(TRIM(audience, $trimChars)) " +
            "IN (?, 'students', 'general', 'all', " +
            "'everyone', 'everybody', 'both', " +
            "'student') OR " +
            bothClause + " OR " +
            genderClause + " OR " +
            synonymClause + " OR " +
            // Round 43 Area C: import stores a blank
            // audience as NULL, and TRIM(NULL) = ''
            // is never true in SQLite — blank rows
            // never reached this stage at all.
            "((audience IS NULL OR " +
            "TRIM(audience, $trimChars) = '') AND " +
            "($keywordClause))) AND " +
            oppositeExclusionClause + " " +
            "ORDER BY CASE WHEN createdAtMillis " +
            "BETWEEN 946684800000 AND 4102444800000 " +
            "THEN createdAtMillis ELSE 0 END DESC " +
            "LIMIT ?",
        args.toTypedArray()
    )
}

@Dao
interface LocalBookDao {
    // Fix 299 (darja equality fetch): the darja's newest docs first,
    // newest = createdAtMillis desc. Same shape as the Firestore
    // branch (equality on darja [+ type], limit 30).
    // Round 13 Area C (P3-1): TRIM/LOWER in the query — rows
    // imported before import normalization carry " Sadisa " /
    // " Notes ", and the exact equality fetch missed them
    // until the next data file landed.
    @Query(
        "SELECT * FROM local_books WHERE TRIM(darja, char(9,10,11,12,13,28,29,30,31,32,160,5760,8192,8193,8194,8195,8196,8197,8198,8199,8200,8201,8202,8232,8233,8239,8287,12288,173,8203,8204,8205,8288,65279)) = :darja " +
            "AND (:type IS NULL OR LOWER(TRIM(type, char(9,10,11,12,13,28,29,30,31,32,160,5760,8192,8193,8194,8195,8196,8197,8198,8199,8200,8201,8202,8232,8233,8239,8287,12288,173,8203,8204,8205,8288,65279))) = :type) " +
            // Round 14 Area C (P3-5): an out-of-window stored
            // stamp (Long.MAX_VALUE from a broken file, imported
            // before the import clamp) sorts as "no date", not
            // pinned first forever.
            "ORDER BY CASE WHEN createdAtMillis BETWEEN " +
            "946684800000 AND 4102444800000 " +
            "THEN createdAtMillis ELSE 0 END DESC LIMIT :limit"
    )
    suspend fun getByDarja(darja: String, type: String?, limit: Int): List<LocalBookEntity>

    @RawQuery
    suspend fun searchByTokens(query: SupportSQLiteQuery): List<LocalBookEntity>

    // Round 42 Area C (F1): audience-scoped stage.
    @RawQuery
    suspend fun searchAudienceDarja(
        query: SupportSQLiteQuery
    ): List<LocalBookEntity>

    // Fix 306: the type-scoped twin (see buildTokenQueryForType).
    @RawQuery
    suspend fun searchByTokensForType(query: SupportSQLiteQuery): List<LocalBookEntity>

    @Query("SELECT * FROM local_books WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): LocalBookEntity?

    // Fix 303: the books file holds every non-notes book; the notes
    // live in the starter file. The merge keeps the starter's notes
    // and swaps the rest (see LocalDataSync.mergeBooks).
    @Query("SELECT * FROM local_books WHERE LOWER(TRIM(type, char(9,10,11,12,13,28,29,30,31,32,160,5760,8192,8193,8194,8195,8196,8197,8198,8199,8200,8201,8202,8232,8233,8239,8287,12288,173,8203,8204,8205,8288,65279))) = :type")
    suspend fun getByType(type: String): List<LocalBookEntity>

    // Fix 303 (bundled starter, owner spec 15:06): the starter import
    // must NOT wipe the books catalog — it keeps every non-notes book
    // and swaps only the notes (see LocalDataSync.mergeNotes).
    @Query("SELECT * FROM local_books WHERE LOWER(TRIM(type, char(9,10,11,12,13,28,29,30,31,32,160,5760,8192,8193,8194,8195,8196,8197,8198,8199,8200,8201,8202,8232,8233,8239,8287,12288,173,8203,8204,8205,8288,65279))) != 'notes'")
    suspend fun getNonNotes(): List<LocalBookEntity>

    @Query("SELECT COUNT(*) FROM local_books")
    suspend fun count(): Int

    // Round 2 Area C: per-category readiness counts — a table with
    // only notes (or only books) is not a complete catalog.
    @Query("SELECT COUNT(*) FROM local_books WHERE LOWER(TRIM(type, char(9,10,11,12,13,28,29,30,31,32,160,5760,8192,8193,8194,8195,8196,8197,8198,8199,8200,8201,8202,8232,8233,8239,8287,12288,173,8203,8204,8205,8288,65279))) = :type")
    suspend fun countByType(type: String): Int

    @Query("SELECT COUNT(*) FROM local_books WHERE LOWER(TRIM(type, char(9,10,11,12,13,28,29,30,31,32,160,5760,8192,8193,8194,8195,8196,8197,8198,8199,8200,8201,8202,8232,8233,8239,8287,12288,173,8203,8204,8205,8288,65279))) != 'notes'")
    suspend fun countNonNotes(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(entities: List<LocalBookEntity>)

    @Query("DELETE FROM local_books")
    suspend fun deleteAll()

    // Atomic swap: the new file replaces the old table in one
    // transaction — a killed import rolls back and the old data stays
    // (the sync manager parses + verifies the file BEFORE calling
    // this, so a half-written file never reaches here).
    @Transaction
    suspend fun replaceAll(entities: List<LocalBookEntity>) {
        deleteAll()
        insertAll(entities)
    }
}

@Dao
interface LocalQaDao {
    @Query("SELECT * FROM local_qa WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): LocalQaEntity?

    // Fix 293 ("More on this topic"): every question of one book.
    // Round 1 Area C: the old LIMIT 300 silently cut the largest
    // book (1,097 questions in starter v12) to its first 300 rows,
    // so most of the topic list — and the topic filter over it —
    // never saw the rest. No limit now; ORDER BY id gives a stable
    // base order and the caller sorts by numeric id suffix.
    // Round 33 Area C (P4-4): TRIM/LOWER like every
    // other name match — a pre-trim stored row
    // (" Hidayah ") never equalled the tapped book
    // name, so its topic list came back empty.
    @Query(
        "SELECT * FROM local_qa " +
            "WHERE LOWER(TRIM(bookName, char(9,10,11,12,13,28,29,30,31,32,160,5760,8192,8193,8194,8195,8196,8197,8198,8199,8200,8201,8202,8232,8233,8239,8287,12288,173,8203,8204,8205,8288,65279))) = LOWER(TRIM(:bookName, char(9,10,11,12,13,28,29,30,31,32,160,5760,8192,8193,8194,8195,8196,8197,8198,8199,8200,8201,8202,8232,8233,8239,8287,12288,173,8203,8204,8205,8288,65279))) " +
            "ORDER BY id"
    )
    suspend fun getByBookName(bookName: String): List<LocalQaEntity>

    // Durood in Ask (owner order 12 Dec 2026): the durood entries
    // live in this same table under category "Durood", imported from
    // the second data file (durood-vN.json.gz). The starter import
    // reads them back before its replaceAll so a starter update
    // never wipes them; the durood import deletes + re-inserts only
    // its own category, so it never touches the Q&As.
    // Round 34 Area C (F5): LOWER(TRIM()) on BOTH sides
    // of every category match (here and the raw
    // category fetch above) — TRIM alone left legacy
    // "durood"/"DUROOD" rows invisible to preserve/
    // count and undeleted by deleteByCategory, so a
    // re-import duplicated them; the code elsewhere
    // already compares category ignoreCase.
    @Query(
        "SELECT * FROM local_qa " +
            "WHERE LOWER(TRIM(category, char(9,10,11,12,13,28,29,30,31,32,160,5760,8192,8193,8194,8195,8196,8197,8198,8199,8200,8201,8202,8232,8233,8239,8287,12288,173,8203,8204,8205,8288,65279))) = LOWER(TRIM(:category, char(9,10,11,12,13,28,29,30,31,32,160,5760,8192,8193,8194,8195,8196,8197,8198,8199,8200,8201,8202,8232,8233,8239,8287,12288,173,8203,8204,8205,8288,65279)))"
    )
    suspend fun getByCategory(category: String): List<LocalQaEntity>

    @Query(
        "DELETE FROM local_qa " +
            "WHERE LOWER(TRIM(category, char(9,10,11,12,13,28,29,30,31,32,160,5760,8192,8193,8194,8195,8196,8197,8198,8199,8200,8201,8202,8232,8233,8239,8287,12288,173,8203,8204,8205,8288,65279))) = LOWER(TRIM(:category, char(9,10,11,12,13,28,29,30,31,32,160,5760,8192,8193,8194,8195,8196,8197,8198,8199,8200,8201,8202,8232,8233,8239,8287,12288,173,8203,8204,8205,8288,65279)))"
    )
    suspend fun deleteByCategory(category: String)

    @RawQuery
    suspend fun searchByTokens(query: SupportSQLiteQuery): List<LocalQaEntity>

    @Query("SELECT COUNT(*) FROM local_qa")
    suspend fun count(): Int

    @Query(
        "SELECT COUNT(*) FROM local_qa " +
            "WHERE LOWER(TRIM(category, char(9,10,11,12,13,28,29,30,31,32,160,5760,8192,8193,8194,8195,8196,8197,8198,8199,8200,8201,8202,8232,8233,8239,8287,12288,173,8203,8204,8205,8288,65279))) = LOWER(TRIM(:category, char(9,10,11,12,13,28,29,30,31,32,160,5760,8192,8193,8194,8195,8196,8197,8198,8199,8200,8201,8202,8232,8233,8239,8287,12288,173,8203,8204,8205,8288,65279)))"
    )
    suspend fun countByCategory(category: String): Int

    // Round 2 Area C: starter Q&As excluding the durood rows that
    // share this table — durood alone must not read as starter-ready.
    @Query(
        "SELECT COUNT(*) FROM local_qa " +
            "WHERE LOWER(TRIM(category, char(9,10,11,12,13,28,29,30,31,32,160,5760,8192,8193,8194,8195,8196,8197,8198,8199,8200,8201,8202,8232,8233,8239,8287,12288,173,8203,8204,8205,8288,65279))) != LOWER(TRIM(:category, char(9,10,11,12,13,28,29,30,31,32,160,5760,8192,8193,8194,8195,8196,8197,8198,8199,8200,8201,8202,8232,8233,8239,8287,12288,173,8203,8204,8205,8288,65279)))"
    )
    suspend fun countExcludingCategory(category: String): Int

    // Round 66 Area C: ids of non-durood rows for the trimmed
    // cross-file collision guard in importDuroodData.
    @Query(
        "SELECT id FROM local_qa " +
            "WHERE LOWER(TRIM(category, char(9,10,11,12,13,28,29,30,31,32,160,5760,8192,8193,8194,8195,8196,8197,8198,8199,8200,8201,8202,8232,8233,8239,8287,12288,173,8203,8204,8205,8288,65279))) != LOWER(TRIM(:category, char(9,10,11,12,13,28,29,30,31,32,160,5760,8192,8193,8194,8195,8196,8197,8198,8199,8200,8201,8202,8232,8233,8239,8287,12288,173,8203,8204,8205,8288,65279)))"
    )
    suspend fun getIdsExcludingCategory(category: String): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(entities: List<LocalQaEntity>)

    // Files system (25 Dec 2026): library file rows carry id
    // prefix "lib:<fileId>:" so one file can be swapped/updated
    // without touching starter or durood rows.
    @Query("SELECT id FROM local_qa WHERE substr(id, 1, length(:prefix)) = :prefix")
    suspend fun getIdsByIdPrefix(prefix: String): List<String>

    @Query("SELECT COUNT(*) FROM local_qa WHERE substr(id, 1, length(:prefix)) = :prefix")
    suspend fun countByIdPrefix(prefix: String): Int

    @Query("DELETE FROM local_qa WHERE substr(id, 1, length(:prefix)) = :prefix")
    suspend fun deleteByIdPrefix(prefix: String)

    @Query("DELETE FROM local_qa WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    @Query("DELETE FROM local_qa")
    suspend fun deleteAll()

    @Transaction
    suspend fun replaceAll(entities: List<LocalQaEntity>) {
        deleteAll()
        insertAll(entities)
    }
}

@Dao
interface LocalDataMetaDao {
    @Query("SELECT * FROM local_data_meta WHERE `key` = :key LIMIT 1")
    suspend fun getMeta(key: String): LocalDataMetaEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(meta: LocalDataMetaEntity)

    @Query("SELECT * FROM local_data_meta")
    suspend fun getAll(): List<LocalDataMetaEntity>
}
