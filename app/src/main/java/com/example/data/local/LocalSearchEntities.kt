package com.example.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.example.qa.BookEntry
import com.example.qa.QaEntry
import java.util.Locale
import org.json.JSONArray

// Fix 303 (local search, owner order 5 Dec 2026): Book Finder + Ask
// search data lives on the phone now, not in Firestore — the data
// files (GitHub-hosted, versioned JSON, gzip) download in the
// background and land in these tables. Durood, groups, announcements
// and sync stay on Firestore; only search moved. The stored rows are
// the Firestore docs verbatim (same fields, same values), so the
// scorers in BookRepository / QaRepository behave exactly as they did
// on DocumentSnapshots — only the fetch changed (Room instead of a
// Firestore query), never the ranking.
//
// keywordsText / keywordsNormText are the lowercased keywords joined
// with single spaces and padded with one space on each side
// (" kw1 kw2 ") — the DAO matches a whole word with LIKE, which is
// the Room equivalent of Firestore's array-contains-any (whole-value
// equality, not substring). The JSON columns keep the exact list for
// the scorer; the text columns exist only for the fetch.

// Round 14 Area C (P2-2): ONE keyword normalization for every
// import and read path (books, notes, Q&A, durood). Keywords
// arrived as " Hidayah " / "HIDAYAH" / duplicates: the fetch
// text carried the padding (whole-word LIKE missed) and the
// scorer compared case-sensitively against lowercase tokens,
// so a mixed-case keyword never scored, while duplicates
// inflated the matched count. Trim + lowercase + distinct,
// blanks and the JSON-null literal dropped.
// Round 37 Area C (F10): keywords are bounded at
// import AND on read. Nothing capped a hostile/broken
// file (or a row stored before any cap): a mega
// keyword list bloated keywordsJson / keywordsText
// whole and every LIKE fetch scanned it. At most
// MAX_KEYWORDS distinct keywords of at most
// MAX_KEYWORD_CHARS each survive; an overlong keyword
// drops WHOLE, never truncated into a different word
// (the URL/volume never-truncate rule). Lazy sequence
// + take, so a mega input stops being scanned once
// the cap fills.
// Round 38 Area C (NEW-3): the grounding census was
// books-only. Books carry at most 35 raw keywords,
// but the shipped durood file's durood_016 carries
// 137 raw keywords (max 115 chars) — the 128 cap
// silently dropped 9 of them at import and on every
// read. The raw cap now aligns with the norm cap
// (MAX_KEYWORDS_NORM, 192), which already had to hold
// the merged derivation of exactly these rows.
internal const val MAX_KEYWORDS = 192
internal const val MAX_KEYWORD_CHARS = 128

// Round 39 Area C (F9): elements SCANNED are capped,
// not just survivors. distinct().take(192) walked a
// hostile row's millions of duplicate keywords whole
// (x3 per row: keywords + keywordsNorm + derived)
// before 192 distinct ever filled. Shipped rows carry
// at most 137 raw keywords, so scanning 2,048 elements
// is generous headroom; past it the rest of the list
// is simply not read (the survivors already found
// stand, exactly like the take() cap).
internal const val MAX_KEYWORD_SCAN_ELEMENTS = 2_048

internal fun normalizeKeywords(
    keywords: Iterable<String>,
    maxCount: Int = MAX_KEYWORDS
): List<String> =
    keywords.asSequence()
        .take(MAX_KEYWORD_SCAN_ELEMENTS)
        .mapNotNull { raw ->
        // Round 38 Area C (minor): judge length BEFORE
        // the copying folds — trim/lowercase/digit-fold
        // each copied a mega keyword whole before the
        // char cap ever saw it. A raw past the scan
        // bound, or a trimmed core past the fold
        // allowance (airaab marks inflate the raw form
        // of a keyword that folds under the cap, so the
        // allowance is generous), drops whole with no
        // copy made. Index scans only, no substring.
        if (raw.length > MAX_KEYWORD_RAW_SCAN_CHARS) {
            return@mapNotNull null
        }
        var start = 0
        var end = raw.length
        while (start < end && raw[start].isWhitespace()) start++
        while (end > start && raw[end - 1].isWhitespace()) end--
        if (end - start > MAX_KEYWORD_FOLD_CHARS) {
            return@mapNotNull null
        }
        // Round 17 Area C (P3): fold Urdu/Arabic-Indic digits
        // to ASCII on the STORED side too — query tokens fold
        // (Round 16), so a stored keyword "۵" never met the
        // query "5" in the fetch text or the scorer.
        // Round 19 Area C (P3-4): Arabic airaab folds too —
        // a stored "دُرُود" must meet the query "درود" in the
        // fetch text exactly as in the scorer.
        stripArabicDiacritics(
            normalizeUrduDigits(raw.trim().lowercase(Locale.ROOT))
        // Round 29 Area C (P3): trim again after the fold —
        // ornate parentheses / stop marks at a keyword's
        // edges fold to spaces.
        ).trim().takeIf {
            it.isNotEmpty() && it != "null" &&
                it.length <= MAX_KEYWORD_CHARS
        }
    }.distinct().take(maxCount.coerceAtLeast(0)).toList()

// Round 38 Area C (minor): pre-fold keyword bounds
// (see normalizeKeywords). The raw scan bound refuses
// a mega string on length alone; the fold allowance
// bounds the trimmed core that reaches the copying
// folds (4x the char cap covers a fully vocalised
// keyword folding under it).
internal const val MAX_KEYWORD_RAW_SCAN_CHARS = 8_192
internal const val MAX_KEYWORD_FOLD_CHARS = 512

// Round 50 Area C (F2/F4): ONE mark predicate and
// ONE bracket/separator table, shared by the fold
// below, the hawala label judge (LocalDataSync)
// and the ordinal dedup strip (BookRepository),
// so the three can never drift again — the hawala
// judge missed U+0300-U+036F / U+0610-U+0615 /
// U+0674 / U+034F the fold drops (حوال\u0301ہ:
// kept its label whole), and bracket pairs /
// separators landed in one judge at a time.
// Round 50 Area C (F2): the fold also drops the
// Mongolian variation selectors U+180B-U+180D,
// the combining supplements U+1AB0-U+1AFF and
// U+1DC0-U+1DFF, U+0488/U+0489, U+06DE/U+06E9
// and U+FFFD — طالب\u180Bہ split exactly like
// the variation selectors before it.
// Round 51 Area C (F5): the Mn class drops
// GENERALLY, not range by range — طالب\u08D3ہ
// (U+08D3-U+08E1 / U+08E3-U+0902), the Cyrillic
// U+0483-U+0487 and Vedic U+1CD0-U+1CF9 marks
// split/kept the label exactly like the ranges
// before them. Safe for Urdu/Arabic text: the
// fold is search-only (display never touched),
// airaab already drops, ZWNJ is Cf (dropped on
// its own rule), and a census of starter v12
// shows every Mn it carries already sat inside
// the enumerated ranges below — no shipped
// word changes fold, only novel marks stop
// splitting words. The enumerated ranges stay
// for the non-Mn marks (Me/Cf/letters) in them.
internal fun isSharedFoldMark(ch: Char): Boolean {
    val code = ch.code
    // Round 52 Area C (F5): Mc (spacing marks)
    // and Me (enclosing marks) drop generally
    // like Mn — طالب\u093Eہ (Devanagari vowel
    // sign U+093E, Mc) split at the mark in
    // every [^\p{L}\p{N}]+ tokenizer and kept
    // its hawala label, exactly like the Mn
    // forms before it. Census: starter v12 +
    // durood v2 carry ZERO Mc/Me chars, so no
    // shipped word changes fold. Search-fold
    // only (display untouched): dropping an
    // Indic vowel sign merges words differing
    // only by that sign, the same trade the
    // airaab fold already makes, and it JOINS
    // the token the split used to shatter.
    return Character.getType(ch) ==
        Character.NON_SPACING_MARK.toInt() ||
        Character.getType(ch) ==
        Character.COMBINING_SPACING_MARK.toInt() ||
        Character.getType(ch) ==
        Character.ENCLOSING_MARK.toInt() ||
        code in 0x064B..0x065F ||
        code == 0x0670 || code == 0x0640 ||
        code in 0x06D6..0x06DC ||
        code in 0x06DF..0x06E4 ||
        code == 0x06E5 || code == 0x06E6 ||
        code in 0x06E7..0x06E8 ||
        code in 0x06EA..0x06ED ||
        code == 0x06DE || code == 0x06E9 ||
        code == 0x200C || code == 0x200D ||
        code in 0x0610..0x0615 ||
        code in 0x0616..0x061A ||
        code in 0x2060..0x2064 ||
        code == 0xFEFF || code == 0x00AD ||
        code == 0x061C ||
        code == 0x200E || code == 0x200F ||
        code in 0x202A..0x202E ||
        code in 0x2066..0x2069 ||
        code in 0xFE00..0xFE0F ||
        code in 0xFE20..0xFE2F ||
        code in 0x20D0..0x20FF ||
        code == 0xFFFC || code == 0xFFFD ||
        (code < 0x20 && code !in 9..13 &&
            code !in 28..31) ||
        code == 0x7F || code == 0x85 ||
        code == 0x0621 || code == 0x0674 ||
        code in 0x0300..0x036F ||
        code == 0x02BF || code == 0x02BE ||
        code in 0x180B..0x180D ||
        code == 0x180E || code == 0x034F ||
        code in 0x1AB0..0x1AFF ||
        code in 0x1DC0..0x1DFF ||
        code == 0x0488 || code == 0x0489
}

// Round 50 Area C (F4): every bracket pair that
// wraps a hawala label or an ordinal volume —
// 〖〗 (U+3016/17), 〘〙, 〚〛, ｢｣ and ⟪⟫ join
// the pairs Rounds 47-49 landed one at a time.
// Round 51 Area C (F5): 『』 (U+300E/F), ｟｠
// (U+FF5F/60), ⟦⟧ (U+27E6/7), ⟨⟩ (U+27E8/9)
// and the ornate ﴿﴾ (U+FD3F/FD3E — the fold
// spaces them, the raw hawala wraps in them)
// join the same one table.
internal val SHARED_BRACKET_PAIRS:
    List<Pair<Char, Char>> = listOf(
        '(' to ')', '[' to ']', '{' to '}',
        '\uFF08' to '\uFF09',
        '\uFF3B' to '\uFF3D',
        '\uFF5B' to '\uFF5D',
        '\u3010' to '\u3011',
        '\u00AB' to '\u00BB',
        '\u3008' to '\u3009',
        '\u300A' to '\u300B',
        '\u300C' to '\u300D',
        '\u3014' to '\u3015',
        '\u2039' to '\u203A',
        '\u3016' to '\u3017',
        '\u3018' to '\u3019',
        '\u301A' to '\u301B',
        '\uFF62' to '\uFF63',
        '\u27EA' to '\u27EB',
        '\u300E' to '\u300F',
        '\uFF5F' to '\uFF60',
        '\u27E6' to '\u27E7',
        '\u27E8' to '\u27E9',
        '\uFD3F' to '\uFD3E',
        // Round 52 Area C (F5): curly quotes
        // and superscript/subscript parens wrap
        // like the rest — “حوالہ: کتاب” /
        // ⁽حوالہ: کتاب⁾ kept the label whole.
        '\u201C' to '\u201D',
        '\u2018' to '\u2019',
        '\u207D' to '\u207E',
        '\u208D' to '\u208E',
        // Round 53 Area C (F8): the small-form
        // brackets U+FE59-U+FE5E and the
        // ⦅⦆ (U+2985/6), ❨❩ (U+2768/9) and
        // ⟬⟭ (U+27EC/D) pairs wrap like the
        // rest — ﹙حوالہ: کتاب﹚ / ⦅حوالہ: کتاب⦆
        // kept the label whole.
        '\uFE59' to '\uFE5A',
        '\uFE5B' to '\uFE5C',
        '\uFE5D' to '\uFE5E',
        '\u2985' to '\u2986',
        '\u2768' to '\u2769',
        '\u27EC' to '\u27ED',
        // Round 54 Area C (F7): ⦃⦄ (U+2983/4)
        // and ❪❫ (U+276A/B) wrap like the rest.
        '\u2983' to '\u2984',
        '\u276A' to '\u276B',
        // Round 55 Area C (F7): the remaining
        // bracket ornaments ❬❭❮❯❰❱❲❳❴❵
        // (U+276C-U+2775) wrap like the rest.
        '\u276C' to '\u276D',
        '\u276E' to '\u276F',
        '\u2770' to '\u2771',
        '\u2772' to '\u2773',
        '\u2774' to '\u2775',
        // Round 56 Area C (F7): ⦗⦘ (U+2987/8),
        // ⸢⸣ (U+2E22/3) and ⸨⸩ (U+2E28/9)
        // wrap like the rest.
        '\u2987' to '\u2988',
        '\u2E22' to '\u2E23',
        '\u2E28' to '\u2E29',
        // Round 57 Area C (F7): the
        // remaining bracket pairs wrap
        // like the rest — ⦉⦊⦋⦌⦍⦎⦏⦐
        // (2989-2990), ⦑⦒⦓⦔⦕⦖⧙⧚,
        // ⁅⁆, ⌈⌉⌊⌋, ⸂⸃⸄⸅⸉⸊⸌⸍⸜⸝⸠⸡.
        '\u2989' to '\u298A',
        '\u298B' to '\u298C',
        '\u298D' to '\u298E',
        '\u298F' to '\u2990',
        '\u2991' to '\u2992',
        '\u2993' to '\u2994',
        '\u2995' to '\u2996',
        '\u2999' to '\u299A',
        '\u2045' to '\u2046',
        '\u2308' to '\u2309',
        '\u230A' to '\u230B',
        '\u2E02' to '\u2E03',
        '\u2E04' to '\u2E05',
        '\u2E09' to '\u2E0A',
        '\u2E0C' to '\u2E0D',
        '\u2E1C' to '\u2E1D',
        '\u2E20' to '\u2E21',
        // Round 58 Area C (F12): the last
        // bracket pairs wrap like the rest
        // — ⦗⦘ (2997/8), ⸤⸥⸦⸧
        // (2E24-2E27), ⧘⧙ (29D8/9),
        // ⧼⧽ (29FC/FD), ⟅⟆ (27C5/6)
        // and ᚛᚜ (169B/C).
        '\u2997' to '\u2998',
        '\u2E24' to '\u2E25',
        '\u2E26' to '\u2E27',
        '\u29D8' to '\u29D9',
        '\u29FC' to '\u29FD',
        '\u27C5' to '\u27C6',
        '\u169B' to '\u169C',
        // Round 59 Area C (F2): the next
        // bracket pairs wrap like the rest
        // — 〈〉 (2329/A), ⟮⟯ (27EE/F),
        // ⧚⧛ (29DA/B), ⹕-⹜ (2E55-5C)
        // and the vertical presentation
        // forms FE35-FE48.
        '\u2329' to '\u232A',
        '\u27EE' to '\u27EF',
        '\u29DA' to '\u29DB',
        '\u2E55' to '\u2E56',
        '\u2E57' to '\u2E58',
        '\u2E59' to '\u2E5A',
        '\u2E5B' to '\u2E5C',
        '\uFE35' to '\uFE36',
        '\uFE37' to '\uFE38',
        '\uFE39' to '\uFE3A',
        '\uFE3B' to '\uFE3C',
        '\uFE3D' to '\uFE3E',
        '\uFE3F' to '\uFE40',
        '\uFE41' to '\uFE42',
        '\uFE43' to '\uFE44',
        '\uFE45' to '\uFE46',
        '\uFE47' to '\uFE48',
        // Round 60 Area C (F2): ︗︘
        // (FE17/18), 〝〞 (301D/E),
        // ‚/„ low quotes (201A/E, closing
        // ‘/“ like the German form) and
        // ⹂ (2E42) wrap like the rest.
        '\uFE17' to '\uFE18',
        '\u301D' to '\u301E',
        '\u201A' to '\u2018',
        '\u201E' to '\u201C',
        '\u2E42' to '\u2E42',
        // Round 61 Area C (F2):
        // \u201B / \u201F high-reversed
        // quotes (closing \u2019 /
        // \u201D) and \u301F, the low
        // double-prime closer for
        // \u301D, wrap like the rest.
        '\u201B' to '\u2019',
        '\u201F' to '\u201D',
        '\u301D' to '\u301F',
        // Round 62 Area C (F2): the
        // ornament quotes \u275B-\u2760
        // wrap like the rest — \u275B
        // closes \u275C or the low
        // \u275F, \u275D closes \u275E
        // or the low \u2760 (the low
        // closer, like \u301F).
        '\u275B' to '\u275C',
        '\u275B' to '\u275F',
        '\u275D' to '\u275E',
        '\u275D' to '\u2760',
        // Round 64 Area C (F1): the
        // Tibetan brackets ༺༻ (0F3A/B)
        // and ༼༽ (0F3C/D) wrap like
        // the rest (linkify stops
        // there, validator rejects).
        '\u0F3A' to '\u0F3B',
        '\u0F3C' to '\u0F3D'
    )

// Round 50 Area C (F4): every separator char
// between a hawala label and its value, and
// between ordinal volumes / a volume word and
// its ordinal — slash, underscore, plus,
// asterisk and backslash (حوالہ/کتاب kept its
// label, حوالہ / کتاب stranded "/ کتاب") and
// * # @ % ^ join the colon family.
// Round 51 Area C (F5): ؟ (U+061F) and its
// ? / fullwidth twins, ! / ！, • (U+2022),
// · (U+00B7) and 、/。 (U+3001/2 — the ordinal
// dedup's private extra set, now shared) join
// the one table: حوالہ؟کتاب kept its label,
// حوالہ ؟ کتاب stranded "? کتاب", and a
// 、/。 hawala never stripped while the ordinal
// twin did.
internal const val SHARED_LABEL_SEPARATOR_CHARS =
    ":\uFF1A\uFE55\u06D4.-\u2013\u2014" +
        "\u061B;\uFF1B\u060C,\uFF0C" +
        "=\uFF1D|\uFF5C~\uFF5E" +
        "/\uFF0F_\uFF3F+\uFF0B*\uFF0A" +
        "\\\uFF3C&\uFF06#\uFF03@\uFF20" +
        "%\uFF05^\uFF3E" +
        "\u061F?\uFF1F!\uFF01\u2022\u00B7" +
        "\u3001\u3002" +
        // Round 52 Area C (F5): the minus
        // family (fullwidth U+FF0D, U+2212,
        // U+2010/U+2011/U+2012/U+2015,
        // U+FE63), the tilde family (U+301C,
        // U+2053, U+223C) and the full stops
        // (U+FF0E, U+FF61, U+FE52) join the
        // ONE table — the ordinal dedup carried
        // the minus/tilde set as a private
        // extra (removed there), and a hawala
        // separated by any of them kept its
        // label. U+2043 rides along so the
        // ordinal strip loses nothing.
        "\uFF0D\u2212\u2010\u2011\u2012\u2015" +
        "\uFE63\u2043\u301C\u2053\u223C" +
        "\uFF0E\uFF61\uFE52" +
        // Round 53 Area C (F8): the small-form
        // separators ﹐ (U+FE50), ﹔ (U+FE54),
        // ﹖ (U+FE56) and ﹗ (U+FE57) separate
        // like their full-size twins.
        "\uFE50\uFE54\uFE56\uFE57" +
        // Round 54 Area C (F7): the remaining
        // small-form separators ﹑﹘﹟﹠﹡﹢﹦﹨﹪﹫
        // (U+FE51/FE58/FE5F/FE60/FE61/FE62/
        // FE66/FE68/FE6A/FE6B) separate like
        // their full-size twins.
        "\uFE51\uFE58\uFE5F\uFE60\uFE61" +
        "\uFE62\uFE66\uFE68\uFE6A\uFE6B" +
        // Round 55 Area C (F7): ﹤﹥﹩
        // (U+FE64/FE65/FE69) separate like
        // their full-size twins.
        "\uFE64\uFE65\uFE69" +
        // Round 56 Area C (F7): $ < > (and
        // fullwidth twins) separate like
        // their small-form kin above.
        "$<>\uFF04\uFF1C\uFF1E" +
        // Round 57 Area C (F7): quotes,
        // backtick, ÷, × and … separate
        // like the colon family.
        // Round 63 Area C (F13) root fix:
        // the fullwidth grave ｀ (U+FF40)
        // is the backtick's twin — the
        // digit list pattern already read
        // it (jild 3｀4 = {3,4}) and the
        // ordinal parse split on it
        // (awwal｀soum = {1,3}), but this
        // table lacked it, so the dedup
        // ordinal strip stranded "soum"
        // in the base and the twin missed.
        "\"'`\uFF40\u00F7\u00D7\u2026" +
        // Round 58 Area C (F12): ⁚ (205A),
        // ⁝ (205D), ¦ (00A6), ‖ (2016),
        // ⁄ (2044) and ⸮ (2E2E) separate
        // like the colon family.
        "\u205A\u205D\u00A6\u2016" +
        "\u2044\u2E2E" +
        // Round 59 Area C (F12): ⁛ ⁜ ⁞
        // (205B/C/E), ⸭ (2E2D) and the
        // runic ᛬ ᛭ (16EC/D) separate
        // like the colon family; ˗
        // (02D7) joins the minus family.
        "\u205B\u205C\u205E\u2E2D" +
        "\u16EC\u16ED\u02D7" +
        // Round 60 Area C (F12): † ‡ § ¶
        // ※ ⁂ ・ ･ (2020/21, 00A7,
        // 00B6, 203B, 2042, 30FB, FF65)
        // separate like the colon family;
        // (F13) ‣ (2023) lists ordinals
        // like ・; (F5) the new minus
        // ⊖∸⊝ (2296/2238/229D) and dot
        // ⁝⁚ᛪ (205D/205A/16EA) kin.
        "\u2020\u2021\u00A7\u00B6" +
        "\u203B\u2042\u30FB\uFF65" +
        "\u2023\u2296\u2238\u229D" +
        "\u205D\u205A\u16EA" +
        // Round 61 Area C (F12):
        // \u0701 \u0702 \u2030 \u2031
        // \u2032 \u2033 \u203C \u203D
        // separate like the colon
        // family; (F5) the \u2A2A
        // minus and \u0701/\u0702 dot
        // kin ride along.
        "\u0701\u0702\u2030\u2031" +
        "\u2032\u2033\u203C\u203D" +
        "\u2A2A" +
        // Round 62 Area C (F12):
        // \u2034 \u2057 \u0703-\u0709
        // \u060D separate like the
        // colon family; (F5) the
        // \u2A29 minus kin rides
        // along.
        "\u2034\u2057\u060D" +
        "\u0703\u0704\u0705\u0706" +
        "\u0707\u0708\u0709\u2A29" +
        // Round 63 Area C (F12):
        // \u2035-\u2037 \u070A-\u070D
        // separate like the colon
        // family.
        "\u2035\u2036\u2037" +
        "\u070A\u070B\u070C\u070D" +
        // Round 64 Area C (F10):
        // \u2038 \u0700 \u070F
        // separate like the colon
        // family.
        "\u2038\u0700\u070F"

/**
 * Round 19 Area C (P3-4): strip Arabic vocalisation marks
 * (airaab) for SEARCH matching only — display text is never
 * touched. The marks are Unicode category Mn, so every
 * tokenizer splitting on [^\p{L}\p{N}]+ shattered "دُرُود"
 * into single letters (د / ر / و / د), all dropped by the
 * length floor: a vocalised query found nothing and a
 * vocalised stored keyword/title never matched. Folding
 * both sides to the bare letters makes درود find دُرُود
 * and دُرُود find درود. Covers the harakat/tanwin/shadda
 * block, superscript alef, tatweel, and the Quranic
 * annotation marks.
 *
 * Round 24 Area C (P2): the same shared fold also unifies
 * the Arabic/Urdu letter variants, so an Arabic-script
 * question meets the stored Urdu/Arabic words however each
 * side was typed: ك/ک, ي/ی, ه/ہ, ة/ۃ (with ه/ہ), ى (with
 * ی) and أ/إ/آ (with ا). Canonical forms are the URDU
 * letters (ک ی ہ) — rows already on the phone carry those
 * in their fetch text, so only the Arabic-typed side moves.
 * Every search path (query tokenize, stored keywords, fetch
 * text, scorer, book triggers) routes through here, so the
 * two sides can never drift; stored/display strings keep
 * their original letters untouched.
 *
 * Round 28 Area C (P3): three more convergences, judged
 * against the starter data's actual spellings (both forms
 * occur: مسئلہ x143 / مسألة x91, مومن x123 / مؤمن x140).
 * ٱ (U+0671, Quranic alef wasla) folds to ا, so a
 * ٱللَّه query meets the stored الله. ؤ folds to و
 * (مؤمن/مومن both -> مومن). ئ folds to ا — NOT ی: the
 * Arabic مسألة folds أ->ا, ة->ہ giving مسالہ, so the
 * Urdu مسئلہ only meets it if ئ also lands on ا
 * (رئيس/رئیس likewise both -> رایس). Same function on
 * both sides is the safety: distinct words stay distinct
 * (سائل -> ساال, never سال; قائم -> قاام, never قام).
 * ZWNJ (U+200C) is removed outright: it is category Cf,
 * so every [^\p{L}\p{N}]+ tokenizer shattered a
 * ZWNJ-joined keyword/query into pieces that never met
 * the plain joined form; removing it BEFORE the split
 * (every caller folds first) makes ZWNJ and plain
 * spellings one token on both sides.
 *
 * Round 29 Area C (P3): ZWJ (U+200D) is removed the same
 * way — a ZWJ-joined word shattered identically. The
 * Arabic presentation-form ligatures present in the
 * starter data expand to their folded letters: ﷲ
 * (U+FDF2, x237) -> اللہ, so a ﷲ query meets the spelled
 * الله; ﷺ (U+FDFA, x635) -> صلوہ, the folded generic
 * salat token (صلوٰة/صلوۃ fold to the same صلوہ and are
 * already generic in QaRepository) — expanding ﷺ to the
 * full صلى الله عليه وسلم phrase instead would hand
 * every entry carrying the honorific four distinctive
 * tokens and flood a one-word ﷺ query, while the single
 * generic token keeps it exactly as discriminating as
 * "salat" and still lets a distinctive second word find
 * its entry. The other presentation forms in the data
 * are punctuation-like — the ornate parentheses ﴿/﴾
 * (U+FD3F/U+FD3E, x45 each) and the Quranic stop marks
 * U+FC33/U+FCD3 at verse ends — and fold to a space so
 * a keyword wrapped in them is not glued to them in
 * the fetch text (expanding the stop marks to their
 * letter names قح/نح would invent a searchable token).
 *
 * Round 30 Area C (P3): izafat/hamza letter forms in the
 * starter data fold to the plain letters a query carries:
 * ۂ (U+06C2, مقدمۂ x25 keywords) and ۀ (U+06C0, سورۀ) to
 * ہ, ۓ (U+06D3, خلفاۓ) to اے (hamza + yeh barree: the
 * query خلفائے folds ئ->ا, so a bare ے landing would
 * read خلفاے and miss), and ٸ (U+0678, ماٸة) to ا —
 * the same landing as ئ (U+0626) above, so ماٸة and the
 * query مائة (ئ->ا, ة->ہ) both read مااہ. Honorific and
 * bidi marks are removed like ZWNJ/ZWJ: U+0611 in the
 * title قراؑت shattered it into قرا + ت, and the bare
 * hamza ء (U+0621) drops with it — قراءت and قراؑت both
 * read قرات, طلباء and طلبا\u200fء both طلبا (Urdu
 * typing omits the hamza as often as it writes it;
 * دعا/دعاء are one word, and both sides fold alike).
 * U+0613/U+0614/U+0615 are the same
 * family in the data (راشدینؓ, عطارؔ, verse-end ؕ), and
 * LRM/RLM (U+200E/U+200F, طلبا\u200fء) plus the bidi
 * controls/isolates (U+202A-U+202E, U+202C in data;
 * U+2066-U+2069) and variation selectors U+FE0E/U+FE0F
 * (one in data) shattered tokens the same way. The
 * date/verse separators U+0601/U+060D/U+060E stay
 * separators — removing them would glue a year to ھ.
 *
 * Round 31 Area C (P4): the remaining hamza letter
 * forms fold to their base letters — ٶ (U+0676, in the
 * notes data: مٶطا) to و so it meets مؤطا/موطا, ٵ/ٲ/ٳ
 * (U+0675/U+0672/U+0673) to ا, ٷ (U+0677) to ی, and
 * ٴ (U+0674, high hamza, x13 in the starter data)
 * drops like the bare ء. The presentation ligatures
 * ﷽ (U+FDFD) and ﷻ (U+FDFB) expand like ﷲ/ﷺ did —
 * ﷽ to بسم اللہ (the spelled form a query carries;
 * بسم is the discriminating word) and ﷻ to جل جلالہ.
 * Latin query forms fold too: fullwidth letters
 * (ｄｕｒｏｏｄ) to ASCII, accents/macrons stripped
 * (ṣalāt -> salat, duʿā -> dua; ʿ/ʾ drop, combining
 * marks U+0300-U+036F drop so a decomposed ā meets a).
 * ھ (U+06BE) deliberately does NOT fold to ہ: it is
 * the aspirate letter (بھائی/کھانا, x21k in the data),
 * and folding merges real minimal pairs (بھار/بہار —
 * بہار شریعت is a book) for a typing variant the
 * skeleton already softens on the Roman side.
 */
internal fun stripArabicDiacritics(text: String): String =
    buildString(text.length) {
        // Round 47 Area C: CODE-POINT loop — a
        // supplementary-plane Cf (tag characters
        // U+E0001 / U+E0020-U+E007F, e.g. U+E0061)
        // is a surrogate PAIR, and the old Char
        // loop judged each half Cs, never Cf, so
        // both halves survived and split the
        // segment (م<tag>حل read guide,
        // م<tag>طالبہ girls, ش<tag>رح imported
        // non-canonical). Supplementary non-Cf
        // (emoji etc.) appends whole below;
        // supplementary variation selectors
        // U+E0100-U+E01EF drop like U+FE0E/F.
        var index = 0
        while (index < text.length) {
            val codePoint =
                Character.codePointAt(text, index)
            val ch = text[index]
            index += Character.charCount(codePoint)
            when {
                // Round 46 Area C: the FULL Unicode
                // format-control class (Cf) drops —
                // U+200B zero-width space and kin
                // (200B-200F, 202A-202E, 2060-206F,
                // FEFF, 00AD, 061C, 180E) split a
                // segment exactly like ZWNJ did
                // (م\u200Bحل read guide, م\u200Bطالبہ
                // girls, طالب\u200Bان boys).
                Character.getType(codePoint) ==
                    Character.FORMAT.toInt() ||
                    // Round 51 Area C (F5): Mn drops
                    // generally, supplementary plane
                    // too (a surrogate pair judged
                    // Char-wise is Cs, never Mn).
                    Character.getType(codePoint) ==
                    Character.NON_SPACING_MARK.toInt() ||
                    // Round 52 Area C (F5): Mc/Me
                    // drop generally too, the
                    // supplementary plane included
                    // (U+1D165 is Mc — حوال<U+1D165>ہ
                    // split exactly like an Mn).
                    Character.getType(codePoint) ==
                    Character.COMBINING_SPACING_MARK
                        .toInt() ||
                    Character.getType(codePoint) ==
                    Character.ENCLOSING_MARK.toInt() ||
                    codePoint in 0xE0100..0xE01EF ||
                    // Round 50 Area C (F2): the ONE
                    // shared mark predicate (see
                    // isSharedFoldMark) — the hawala
                    // label judge reads the same
                    // table, so they cannot drift.
                    isSharedFoldMark(ch) -> Unit
                // Cluster C (R49): whitespace Cc
                // (tab/LF/VT/FF/CR, FS/GS/RS/US —
                // the codes isSharedFoldMark
                // deliberately exempts) is a
                // SEPARATOR, folded to a plain
                // space like every other
                // separator the fold emits. Left
                // as a raw tab it survived the
                // fold whole ("general\tgirls"
                // never read "general girls"),
                // so a folded-text compare
                // against a space-joined form
                // missed.
                ch.code in 9..13 ||
                    ch.code in 28..31 -> append(' ')
                // Round 29 Area C (P3): presentation forms.
                ch == '\uFDF2' -> append("\u0627\u0644\u0644\u06C1") // ﷲ -> اللہ
                ch == '\uFDFA' -> append("\u0635\u0644\u0648\u06C1") // ﷺ -> صلوہ
                // Round 31 Area C (P4): ﷽ / ﷻ expand to
                // their spelled forms (see above).
                ch == '\uFDFD' -> append(
                    "\u0628\u0633\u0645 \u0627\u0644\u0644\u06C1"
                ) // ﷽ -> بسم اللہ
                ch == '\uFDFB' -> append(
                    "\u062C\u0644 \u062C\u0644\u0627\u0644\u06C1"
                ) // ﷻ -> جل جلالہ
                // Round 31 Area C (P4): hamza letter forms
                // to their base letters (see above).
                ch == '\u0676' -> append('\u0648') // ٶ -> و
                ch == '\u0675' || ch == '\u0672' ||
                    ch == '\u0673' -> append('\u0627') // ٵ/ٲ/ٳ -> ا
                ch == '\u0677' -> append('\u06CC') // ٷ -> ی
                // Round 31 Area C (P4): fullwidth Latin
                // letters to ASCII (lowercase — every
                // caller search-normalizes to lowercase).
                ch.code in 0xFF21..0xFF3A ->
                    append('a' + (ch.code - 0xFF21))
                ch.code in 0xFF41..0xFF5A ->
                    append('a' + (ch.code - 0xFF41))
                // Round 31 Area C (P4): Latin accents /
                // macrons strip to the plain letter.
                ch in "āáàâäãåĀÁÀÂÄÃÅ" -> append('a')
                ch in "ēéèêëĒÉÈÊË" -> append('e')
                ch in "īíìîïĪÍÌÎÏı" -> append('i')
                ch in "ōóòôöõŌÓÒÔÖÕ" -> append('o')
                ch in "ūúùûüŪÚÙÛÜ" -> append('u')
                ch in "ṣṢşŞ" -> append('s')
                ch in "ṭṬ" -> append('t')
                ch in "ḍḌ" -> append('d')
                ch in "ḥḤ" -> append('h')
                ch in "ẓẒ" -> append('z')
                ch in "ñÑ" -> append('n')
                ch in "çÇ" -> append('c')
                ch in "ğĞ" -> append('g')
                ch == '\uFC33' || ch == '\uFCD3' || // Quranic stop marks
                    ch == '\uFD3F' || ch == '\uFD3E' -> append(' ') // ﴿ ﴾
                // Round 24 Area C (P2): variant folds (see above).
                ch == '\u0643' -> append('\u06A9') // ك -> ک
                ch == '\u064A' || ch == '\u0649' -> append('\u06CC') // ي / ى -> ی
                ch == '\u0647' || ch == '\u0629' ||
                    ch == '\u06C3' ||
                    // Round 30 Area C (P3): ۂ / ۀ -> ہ.
                    ch == '\u06C2' || ch == '\u06C0' ->
                    append('\u06C1') // ه / ة / ۃ / ۂ / ۀ -> ہ
                // Round 30 Area C (P3): ۓ -> اے (see above).
                ch == '\u06D3' -> append("\u0627\u06D2")
                ch == '\u0622' || ch == '\u0623' ||
                    ch == '\u0625' || ch == '\u0671' ||
                    ch == '\u0626' ||
                    // Round 30 Area C (P3): ٸ lands where
                    // ئ lands (ا), never a bare ئ the query
                    // side would fold further.
                    ch == '\u0678' ->
                    append('\u0627') // آ/أ/إ/ٱ/ئ/ٸ -> ا (ئ: Round 28)
                ch == '\u0624' -> append('\u0648') // ؤ -> و (Round 28)
                codePoint > 0xFFFF ->
                    appendCodePoint(codePoint)
                else -> append(ch)
            }
        }
    }

// Round 17 Area C (P3): the ONE search-token skeleton, shared
// by the query side (QaRepository.normalizeToken) and the
// stored side (deriveKeywordsNorm below) so the two can never
// drift. Number words canonicalize to their digit; a Latin
// token strips vowels (and a trailing 'y') so Roman-Urdu
// spelling variants meet; non-Latin tokens pass through.
// Round 24 Area C (P2): keys fold through the shared
// normalization too (آٹھ -> اٹھ), or a folded query token
// would miss its number word.
internal val SEARCH_NUMBER_WORDS = mapOf(
    "one" to "1", "ek" to "1", "aik" to "1", "ایک" to "1",
    "two" to "2", "دو" to "2",
    "three" to "3", "teen" to "3", "tin" to "3", "تین" to "3",
    "four" to "4", "chaar" to "4", "char" to "4", "چار" to "4",
    "five" to "5", "paanch" to "5", "panch" to "5", "پانچ" to "5",
    "six" to "6", "chay" to "6", "che" to "6", "چھ" to "6",
    "seven" to "7", "saat" to "7", "سات" to "7",
    "eight" to "8", "aath" to "8", "آٹھ" to "8",
    "nine" to "9", "nau" to "9", "نو" to "9",
    "ten" to "10", "das" to "10", "دس" to "10"
).mapKeys { (word, _) -> stripArabicDiacritics(word) }

internal fun normalizeSearchToken(token: String): String {
    // Round 19 Area C (P3-4): airaab folds on the shared
    // skeleton too, so a token that reaches here still
    // vocalised (a direct caller, a stored phrase) meets
    // its bare form.
    val lower = stripArabicDiacritics(
        normalizeUrduDigits(token.lowercase(Locale.ROOT))
    )
    SEARCH_NUMBER_WORDS[lower]?.let { return it }
    if (!lower.matches(Regex("^[a-z0-9\\- ]+$"))) return lower
    var stripped = lower.replace(Regex("[aeiou]"), "")
    if (stripped.endsWith("y")) stripped = stripped.dropLast(1)
    return if (stripped.length >= 2) stripped else lower
}

/** Cap for a merged keywordsNorm (stored + derived). */
internal const val MAX_KEYWORDS_NORM = 192

/**
 * Round 20 Area C (P3-4): split a calendar year glued to a
 * NON-LATIN word at the digit boundary (پیپر2023 /
 * 2023پیپر); every other token passes through whole —
 * Latin-glued (paper2023) and longer numbers (12023) are
 * codes, not years (Round 19 Area C P3-5 rule, now shared
 * here so the query tokenizer, the stored matcher and the
 * import/write fetch text all judge by the one rule).
 */
internal fun splitGluedCalendarYearToken(token: String): List<String> {
    val prefixGlued = Regex(
        "^([^\\d\\x00-\\x7F]+)((?:19|20)\\d\\d)$"
    ).matchEntire(token)
    if (prefixGlued != null) {
        return listOf(
            prefixGlued.groupValues[1],
            prefixGlued.groupValues[2]
        )
    }
    val suffixGlued = Regex(
        "^((?:19|20)\\d\\d)([^\\d\\x00-\\x7F]+)$"
    ).matchEntire(token)
    if (suffixGlued != null) {
        return listOf(
            suffixGlued.groupValues[1],
            suffixGlued.groupValues[2]
        )
    }
    return listOf(token)
}

private val CALENDAR_YEAR_WORD = Regex("^(?:19|20)\\d\\d$")

/**
 * Round 22 Area C (P3): the parts of a NORMALIZED keyword
 * carrying a calendar year, or null when it carries none.
 * Round 20/21 expanded only the GLUED form (پیپر2023,
 * "(پیپر2023)"): a separator-joined keyword (پیپر-2023,
 * پیپر،2023, (پیپر)2023, پیپر_2023) split into words
 * that needed no glued split, so parts == words read as
 * "no expansion" and only the whole sat in the fetch text
 * — the whole-word LIKE for " 2023 " / " پیپر " missed
 * and the book scorer judged the whole zero, while
 * containsCalendarYear (which splits on separators)
 * accepted the same keyword for the year filter. The
 * trigger is now the year itself: any word that IS a
 * calendar year (separator-joined, space-joined phrase,
 * or split out of a glued word) expands the keyword to
 * its parts. A keyword with no year word never expands,
 * so hyphenated names (faizan-e-madina) keep scoring and
 * fetching exactly as before, and Latin-glued / longer
 * numbers (paper2023, پیپر-12023, پیپر-20230) stay whole
 * — codes, not years.
 */
internal fun calendarYearKeywordParts(keyword: String): List<String>? {
    val parts = keyword.split(Regex("[^\\p{L}\\p{N}]+"))
        .filter { it.isNotEmpty() }
        .flatMap { word -> splitGluedCalendarYearToken(word) }
    return parts.takeIf { list ->
        list.any { CALENDAR_YEAR_WORD.matches(it) }
    }
}

/**
 * Round 31 Area C (P3-2): filler words that carry no
 * matching signal, judged on the STORED side too.
 * normSingles derived them into keywordsNorm/fetch
 * text (an English question's in/on/to/and rode in as
 * "keywords"), so an entry sharing only filler with
 * the query passed the scorer's two-signal floor
 * ("ruling on fasting in ramadan" matched an entry
 * carrying only in+on). The query tokenizers drop the
 * same words (QaRepository/BookRepository STOPWORDS —
 * keep the three lists in step); filtering here makes
 * the stored side agree. Census against starter-v12:
 * "will" is filler in every Q&A (x185, all auxiliary)
 * but content in one book ("madani will" =
 * wasiyat-nama), so it is a stopword here and in
 * QaRepository, deliberately NOT in BookRepository.
 */
internal val SEARCH_STOPWORDS = setOf(
    "kya", "kia", "hai", "hain", "ha", "hy", "ka", "ki", "ke", "ko", "se",
    "mein", "main", "mn", "aur", "ya", "yeh", "ye", "woh", "wo", "kis",
    "kaisa", "kaise", "kahan", "kab", "toh", "bhi", "hi", "na", "nahi",
    "ap", "aap", "mujhe", "mera", "meri", "mere", "iska", "iski", "us",
    "uski", "uska", "kuch", "konsa", "konsi", "kitna", "kitni",
    "what", "is", "the", "a", "an", "of", "how", "why", "when", "where",
    "are", "do", "does", "can", "should", "please", "tell", "me", "about",
    "in", "on", "for", "to", "and", "or", "with", "from", "by", "at",
    "this", "that", "you", "not", "will",
    "par", "per", "wala", "karna", "hota", "batao",
    "کیا", "ہے", "ہیں", "کا", "کی", "کے", "کو", "سے", "میں", "اور", "یا",
    "یہ", "وہ", "تو", "بھی", "نہیں", "مجھے", "میرا", "میری", "کچھ",
    "کون", "کونسا", "کیسا", "کتنا",
    "پر", "ہو", "لیے", "والا", "بعد", "کرنا",
    "ما", "في", "من", "على", "هل", "كيف"
).map { stripArabicDiacritics(it) }.toSet()

private fun normSingles(texts: List<String>): List<String> =
    // Round 19 Area C (P3-4): strip airaab BEFORE the split —
    // the marks are Mn, so splitting first shatters a
    // vocalised word into single letters.
    // Round 20 Area C (P3-4): a glued Urdu year in a stored
    // keyword/title (پیپر2023) expands to its parts, so the
    // scorer's singles meet the split query tokens (پیپر /
    // 2023) instead of one glued token nothing equals.
    texts.flatMap {
        stripArabicDiacritics(normalizeUrduDigits(it.lowercase(Locale.ROOT)))
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .flatMap { word -> splitGluedCalendarYearToken(word) }
    }
        .filter {
            (it.length >= 2 ||
                (it.isNotEmpty() && it.all { c -> c.isDigit() })) &&
                // Round 31 Area C (P3-2): filler never
                // derives into the stored norm/fetch text.
                it !in SEARCH_STOPWORDS
        }
        .map { normalizeSearchToken(it) }
        .filter { it.isNotEmpty() }

/**
 * Round 18 Area C (P3-4): expand stored keywordsNorm PHRASES
 * into single skeleton tokens. A phrase entry ("khwab mein
 * ziyarat") never equals a single query token in the fetch
 * text or the scorer, so phrase-only rows were unfindable
 * by any one word of the phrase.
 */
internal fun expandKeywordsNorm(keywordsNorm: List<String>): List<String> =
    normSingles(
        normalizeKeywords(keywordsNorm, MAX_KEYWORDS_NORM)
    ).distinct()

/**
 * Round 17 Area C (P3): derive keywordsNorm when the data
 * file carries none. The fetch matches ONLY keywordsNormText,
 * so an entry without keywordsNorm was unfindable however
 * good its keywords/title were (the scorer fallback never
 * saw it). Keywords first (split into words — a phrase
 * keyword's skeleton never equals a single query token),
 * then the title/question words.
 *
 * Round 18 Area C (P3-4): the sources MERGE instead of
 * keywords-OR-fallback. Name-only keywords (a Durood whose
 * keywords are just its name) used to suppress the
 * title/question/fazilat derivation entirely, so a fazilat
 * word (khwab / shifa / rizq) never reached the fetch. The
 * old 64 cap also cut the merged tail; see MAX_KEYWORDS_NORM.
 */
/**
 * Round 19 Area C (P3-6): fair (round-robin) merge under a
 * cap. The old stored-first concatenation let one long
 * source consume the whole 192 cap and cut the other
 * source's tail entirely — a Durood whose stored
 * keywordsNorm expanded past the cap lost every derived
 * fazilat word, and a keyword-heavy entry lost its
 * title/fazilat derivation. Interleaving keeps the head of
 * BOTH sources (each list is roughly importance-ordered);
 * when one source runs out, the other fills the rest.
 */
internal fun fairMergeKeywordsNorm(
    first: List<String>,
    second: List<String>,
    cap: Int = MAX_KEYWORDS_NORM
): List<String> {
    val out = ArrayList<String>(minOf(cap, first.size + second.size))
    val seen = HashSet<String>()
    var i = 0
    while (out.size < cap && (i < first.size || i < second.size)) {
        if (i < first.size && seen.add(first[i])) out.add(first[i])
        if (out.size < cap && i < second.size && seen.add(second[i])) {
            out.add(second[i])
        }
        i++
    }
    return out
}

internal fun deriveKeywordsNorm(
    keywords: List<String>,
    fallbackTexts: List<String> = emptyList()
): List<String> {
    val fromKeywords = normSingles(normalizeKeywords(keywords))
    val fromFallback = normSingles(fallbackTexts)
    // Round 19 Area C (P3-6): fair merge — keywords first
    // used to cut the title/fazilat fallback tail.
    return fairMergeKeywordsNorm(fromKeywords, fromFallback)
}

/**
 * Round 18 Area C (P3-4): the one merged keywordsNorm —
 * stored entries expanded to singles, plus everything
 * derived from keywords and the title/question/fazilat
 * fallback texts. Import, entity write and entity read all
 * route through here so fetch text and scorer agree.
 */
internal fun mergeKeywordsNorm(
    storedNorm: List<String>,
    keywords: List<String>,
    fallbackTexts: List<String> = emptyList()
): List<String> =
    // Round 19 Area C (P3-6): fair merge — the stored
    // expansion first used to consume the cap and cut the
    // derivation (title/question/fazilat words) entirely.
    fairMergeKeywordsNorm(
        expandKeywordsNorm(storedNorm),
        deriveKeywordsNorm(keywords, fallbackTexts)
    )

internal fun keywordsToText(
    keywords: List<String>,
    maxCount: Int = MAX_KEYWORDS
): String =
    // Round 20 Area C (P3-4): expand glued Urdu-year parts
    // at import/write. The fetch is a whole-word LIKE over
    // this padded text, so a stored keyword "پیپر2023" sat
    // in the text as one word and a "2023" (or "پیپر")
    // fetch token never matched it — the entry was
    // unfindable by its own year however well the scorer
    // and year filter judged it. The whole glued form
    // stays (a glued query token still meets it) and its
    // parts join it. Rows already on the phone refresh on
    // the next data-file import, like every fetch-text fix.
    // Round 21 Area C (P3-2): words split on non-letter/
    // digit, like normSingles — whitespace-only splitting
    // left "(پیپر2023)" / "پیپر2023،" as one punctuated
    // word the anchored glued-year rule never matched, so
    // the parts never reached the fetch text. (Airaab is
    // already folded by normalizeKeywords, so the split
    // cannot shatter a vocalised word.)
    // Round 22 Area C (P3): separator-joined years expand
    // too (پیپر-2023 / پیپر،2023 / (پیپر)2023 /
    // پیپر_2023) — see calendarYearKeywordParts. A phrase
    // already space-joined ("قطبی پیپر 2023") exposes
    // every part as a whole word in the padded text, so
    // its text stays exactly as before; only a keyword
    // whose parts are not already space-separated gains
    // them beside the whole.
    normalizeKeywords(keywords, maxCount)
        .flatMap { keyword ->
            val parts = calendarYearKeywordParts(keyword)
            if (parts == null ||
                keyword == parts.joinToString(" ")
            ) {
                listOf(keyword)
            } else {
                listOf(keyword) + parts
            }
        }
        .distinct()
        .joinToString(" ")
        .let { if (it.isBlank()) "" else " $it " }

internal fun keywordsToJson(
    keywords: List<String>,
    maxCount: Int = MAX_KEYWORDS
): String =
    JSONArray(normalizeKeywords(keywords, maxCount)).toString()

internal fun keywordsFromJson(
    json: String,
    maxCount: Int = MAX_KEYWORDS
): List<String> {
    if (json.isBlank()) return emptyList()
    return try {
        val array = JSONArray(json)
        // Round 1 Area C: a JSON null element optStrings to the text
        // "null" — never a keyword.
        // Round 14 Area C (P2-2): normalize on READ too — rows
        // already on the phone keep their mixed-case/padded
        // keywords until the next data file lands.
        normalizeKeywords(
            sequence {
                for (i in 0 until array.length()) {
                    if (!array.isNull(i)) yield(array.optString(i))
                }
            }.asIterable(),
            maxCount
        )
    } catch (_: Exception) {
        emptyList()
    }
}

// Round 1 Area C: rows imported before the JSON-null fix carry the
// literal text "null" in nullable fields (year/volume/audience/
// reference...). They stay until the next data file lands, so the
// entity -> entry mapping cleans them here: "null" reads as absent,
// which also restores the darja/audience fallbacks on old rows.
internal fun cleanNullText(value: String?): String =
    value?.takeIf { it.isNotBlank() && it != "null" } ?: ""

internal fun cleanNullTextOrNull(value: String?): String? =
    value?.takeIf { it.isNotBlank() && it != "null" }

// Round 36 Area C (C5): the one URL length bound for
// data-file links (bookDownloadUrl/bookPageUrl/
// downloadUrl/coverUrl/driveUrl), the same 2048 the
// announcement/QaConfig URLs carry. Import drops an
// overlong field to blank; the read side bounds rows
// stored before the import cap the same way, so a
// multi-MB URL never reaches ACTION_VIEW / Coil.
// Never truncated — a cut URL is a wrong URL.
internal const val MAX_DATA_URL_CHARS = 2_048

internal fun boundedStoredUrl(value: String?): String =
    cleanNullText(value).trim()
        .takeIf { it.length <= MAX_DATA_URL_CHARS } ?: ""

// Round 14 Area C (P3-5): local-data numerics are bounded at
// import AND on read (display/sort), so a hostile/broken data
// file cannot pin a book first forever (createdAtMillis =
// Long.MAX_VALUE), render "Infinity MB", or sort/display a
// volume of -5 / 999999999999. Out-of-window created stamps
// read as "no date" (0, the existing unset meaning); sizes
// clamp to a generous real-book ceiling; a numeric volume
// outside 1..1000 is dropped, never clamped into a fake jild.
internal const val MAX_BOOK_SIZE_BYTES = 2L * 1024L * 1024L * 1024L
internal const val MAX_BOOK_SIZE_MB = 2048.0
internal const val MAX_BOOK_VOLUME = 1000
internal const val MIN_BOOK_CREATED_AT_MILLIS = 946_684_800_000L // 2000-01-01 UTC
internal const val MAX_BOOK_CREATED_AT_MILLIS = 4_102_444_800_000L // 2100-01-01 UTC

internal fun clampBookSizeBytes(value: Long): Long =
    value.coerceIn(0L, MAX_BOOK_SIZE_BYTES)

internal fun clampBookSizeMB(value: Double): Double =
    if (value.isFinite()) value.coerceIn(0.0, MAX_BOOK_SIZE_MB) else 0.0

internal fun clampBookCreatedAtMillis(value: Long): Long =
    if (value in MIN_BOOK_CREATED_AT_MILLIS..MAX_BOOK_CREATED_AT_MILLIS) value else 0L

// Round 28 Area C (P3): the prefixed form captures an
// optional decimal too — "Jild 2.5" used to capture just
// the integer 2 and silently display/sort as Jild 2, while
// a bare "2.5" was rejected. A decimal volume is now
// judged whole on both forms: integral (2.0, the JSON
// numeric shape) is that volume, fractional (2.5) is no
// volume at all — never truncated.
// Round 32 Area C (P3-1): حصہ / hissa / part name a stored
// volume too, exactly as the Round 31 query side already
// treated them — 72 stored rows carry "حصہ N" and 169
// titles end in it, yet volumeNumber read null, so the
// volume filter dropped them, ordering put them last and
// "حصہ-18" never deduped against "حصہ 18". Latin forms
// carry a word boundary so "counterpart 2" is no volume.
// Round 35 Area C (F3): the Arabic volume words join
// every volume regex — المجلد الأول… (سنن النسائي) and
// الجزء الثاني… (صحيح مسلم) titles carried no volume
// field, and the ordinal was mapped but the volume
// word was not, so they read unnumbered. With/without
// ال, raw and hamza-folded (الجزء -> الجز, جزء -> جز
// under stripArabicDiacritics, which the dedup base
// already passed through). Longest first, so المجلد
// wins over the جلد inside it. جزء is also a generic
// word, so it only ever parses beside a number or an
// ordinal — the same guard every volume word here
// already carries (prefix needs digits, the ordinal
// parse needs the ordinal word adjacent).
internal const val BOOK_VOLUME_WORD_PATTERN =
    // Round 52 Area C (F1): volume before vol —
    // the anchored body strip matched "vol" and
    // stranded "ume 3 up to 5", so a volume-word
    // combined field never parsed.
    "\\bjild|المجلد|مجلد|جلد|\\bvolume|\\bvol\\.?|" +
        "\\bhissa|حصہ|\\bpart|الجزء|جزء|الجز|جز"

// Round 38 Area C (NEW-4): the volume words as they
// appear AFTER the numbers in a reversed combined
// phrase. The word-first pattern's Latin \\b anchors
// cannot match glued to a digit ("3/4jild" — digit
// and letter are both word chars), and the reversed
// extractor demanded a separator, so "3/4: jild",
// "3/4jild" and "(3/4)جلد" parsed no combined volume
// while "jild: 3/4" and the single "2jild" did.
// Plurals first (jilden/volumes/جلدیں name the set
// like the singular); callers bound the tail with a
// letter lookahead, so جز inside جزیرہ (island),
// جلد inside جلدی and part inside partial still
// name no volume — the generic-جز guard.
internal const val BOOK_VOLUME_REVERSED_WORD_PATTERN =
    "jilden|jildain|jildon|jildoun|jild|" +
        "المجلد|مجلد|جلدیں|جلدوں|جلد|" +
        "volumes|volume|vol\\.?|" +
        "hissay|hissain|hisson|hissoun|hisse|hissa|" +
        "حصے|حصوں|حصہ|parts|part|الجزء|جزء|الجز|جز"

// Round 39 Area C (F6): what may stand between a
// volume word and its number. The single-volume
// forms جلد نمبر 2 / "jild number 2" / "jild no 2"
// and the parenthesized جلد (2) / "jild (2)" parsed
// no volume in query, title or field, while their
// combined twins (جلد نمبر 3/4 aside, جلد-(3/4))
// did. The gap is separators plus an OPTIONAL
// نمبر/number/no word (longest first, so "number"
// wins over "no"; the digit that must follow keeps
// "jild note 2" / "jild normal 2" from matching —
// after "no" the next chars are letters, not a
// separator or digit). Callers add the optional
// opening paren for single numbers; the combined
// extractor keeps the paren inside its capture.
// Round 53 Area C (F9): a SPACED minus
// before the digits is a sign, never a
// separator — جلد -2 / جلد ⁻2 (folded
// to '-') is no volume, while the glued
// جلد-2 / "jild-2" separator form stays
// volume 2. The old [\\s\\-:_]* gap ate
// the sign whole and captured 2.
internal const val BOOK_VOLUME_WORD_NUMBER_GAP =
    // Round 54 Area C (F8): a spaced minus
    // ("jild - 2") is a SIGN like "jild -2",
    // never a separator — the old \\s+-\\s+
    // alternative ate it and captured 2.
    // The glued "jild-2" / "jild- 2"
    // separator forms stay volume 2.
    "(?:-\\s*|\\s*[:_]\\s*|\\s+)?" +
        "(?:(?:نمبر|number|no)\\.?" +
        "(?:-\\s*|\\s*[:_]\\s*|\\s+)?)?"

// Round 39 Area C (F6): the reversed single-volume
// phrase — number before the word, colon-joined
// ("2: jild", the combined "3/4: jild" twin) or
// parenthesized ("(2) جلد" / "(2)جلد" / "(2) jild").
// Singular words only with the plural/tail guard:
// "(2) جلدیں" / "2 jilden" is a COUNT of volumes,
// never volume 2 (the Round 32 rule).
internal const val BOOK_VOLUME_REVERSED_SINGULAR_PATTERN =
    "jild|المجلد|مجلد|جلد|volume|vol\\.?|hissa|حصہ|part|" +
        "الجزء|جزء|الجز|جز"

// Round 62-64 Area C (F5/F11) root fix: an
// exponent-position mark that is NOT e
// (ⓠ U+24E0 / ə U+1D4A, owner guards) makes
// the whole numeric token malformed —
// "جلد 2ⓠ0" truncated to volume 2 by the
// prefix capture, while the manifest judge
// rejected its twin. A single-volume capture
// must not be followed by a letter/mark/
// symbol plus a digit (the exponent tail
// shape); a plain suffix with no digit
// ("jild 2a", "2nd", "2jild") still reads
// as before, and a real exponent is already
// inside the capture ("2e1" = 20). Every
// single-volume judge (field/query/title/
// dedup strip) carries this one guard; the
// field judge applies it as a tail check so
// normalizeBookVolume still sees the prefix
// as numeric-looking and drops the label.
internal const val BOOK_VOLUME_EXPONENT_TAIL_GUARD =
    "(?![\\p{L}\\p{M}\\p{S}][+-]?\\d)"

// The reversed/count captures' twin: the
// capture must not START at the tail digit
// of a malformed exponent token either —
// "2ⓠ5 jild" matched its trailing 5 as
// the volume once the 2 was guarded. Not
// preceded by a digit/dot (mid-number, as
// before) nor by digit+mark (the tail).
internal const val BOOK_VOLUME_CAPTURE_LOOKBEHIND =
    "(?<![\\d.]|\\d[\\p{L}\\p{M}\\p{S}])"

private val BOOK_VOLUME_PREFIX =
    Regex(
        "(?i)($BOOK_VOLUME_WORD_PATTERN)" +
            "$BOOK_VOLUME_WORD_NUMBER_GAP\\(?\\s*" +
            "(-?\\d+(?:\\.\\d+)?" +
                "(?:[eE][+-]?\\d+)?)"
    )

// Round 39 Area C (F6): reversed single in a FIELD
// ("2 جلد" / "2: jild" / "(2)جلد") — the field twin
// of the query reversed forms. Anchored to the
// whole field (separators aside) so a label merely
// mentioning a number and a volume word in prose
// never mints a volume.
private val BOOK_VOLUME_REVERSED_FIELD = Regex(
    // Round 53 Area C (F9): the leading run
    // no longer eats a minus sign —
    // "⁻2 جلد" is no volume like "-2 جلد".
    "(?i)^[\\s:_]*\\(?\\s*(-?\\d+(?:\\.\\d+)?" +
        "(?:[eE][+-]?\\d+)?)\\s*\\)?" +
        "[\\s\\-_:]*" +
        "(?:$BOOK_VOLUME_REVERSED_SINGULAR_PATTERN)" +
        "(?![a-z\\u0600-\\u06FF])[\\s\\-:_]*$"
)

// Round 33 Area C (P4-1): an ordinal WORD names the
// volume too — رسائل رضویہ جلد اول / جلد دوم carry the
// word in the volume field itself (census: جلد اول/دوم
// volume rows; titles جلد/حصہ اول، دوم، سوم، چہارم،
// پنجم، ششم، ہفتم، ہشتم، نہم، دہم and the Arabic
// الأول..السادس), yet volumeNumber read null, so the
// volume filter kept BOTH rows ("pehli jild" returned
// the pair) and ordering put them last. The map is the
// Urdu/Persian + Arabic ordinal set 1..10 plus the
// Roman spellings a query types (awwal/doum/...);
// keys fold through the shared normalization (اوّل ->
// اول, الأول -> الاول) like every other word table.
private val BOOK_VOLUME_ORDINAL_WORDS = mapOf(
    "اول" to 1, "الأول" to 1, "awwal" to 1, "awal" to 1,
    "دوم" to 2, "دوئم" to 2, "الثاني" to 2, "ثاني" to 2,
    // Round 35 Area C (F6): "dom" — the accepted doum
    // spelling at every darja site — was missing here,
    // so "jild dom" / a bare "dom" field read no volume.
    // Round 41 Area C (NEW4): "doam" likewise — the
    // shipped darja synonym spelling (aamma doam)
    // read no volume, so "bahar jild doam" matched
    // no row among the 52 doam-keyword rows.
    "doum" to 2, "dowm" to 2, "dom" to 2, "doam" to 2,
    "سوم" to 3, "سوئم" to 3, "الثالث" to 3, "ثالث" to 3,
    "soum" to 3, "soom" to 3,
    "چہارم" to 4, "الرابع" to 4, "رابع" to 4,
    "chaharam" to 4, "chaharum" to 4,
    "پنجم" to 5, "الخامس" to 5, "خامس" to 5,
    "panjam" to 5, "panjum" to 5,
    "ششم" to 6, "السادس" to 6, "سادس" to 6,
    "shasham" to 6, "shashum" to 6,
    "ہفتم" to 7, "السابع" to 7, "سابع" to 7, "haftum" to 7,
    "ہشتم" to 8, "الثامن" to 8, "ثامن" to 8, "hashtum" to 8,
    "نہم" to 9, "التاسع" to 9, "تاسع" to 9, "nahum" to 9,
    "دہم" to 10, "العاشر" to 10, "عاشر" to 10, "dahum" to 10,
    // Round 43 Area C: English ordinals — "part
    // first and second" carried no volume set.
    // The dedup strip pattern derives from this
    // map, so the strip span covers them too.
    "first" to 1, "second" to 2, "third" to 3,
    "fourth" to 4, "fifth" to 5, "sixth" to 6,
    "seventh" to 7, "eighth" to 8, "ninth" to 9,
    "tenth" to 10
).mapKeys { stripArabicDiacritics(it.key.lowercase(Locale.ROOT)) }

// Round 35 Area C (F3): Arabic volume words too,
// folded like the ordinal keys (الجزء -> الجز,
// جزء -> جز) — the words judged here are folded.
private val BOOK_VOLUME_WORDS = setOf(
    "jild", "جلد", "vol", "volume", "hissa", "حصہ", "part",
    "المجلد", "مجلد", "الجزء", "جزء"
).map { stripArabicDiacritics(it.lowercase(Locale.ROOT)) }.toSet()

// Round 34 Area C (F1): the darja stage words whose
// following ordinal completes the STAGE phrase
// (عامہ اول = first year), never a volume. Folded
// like the ordinal keys above.
private val DARJA_STAGE_WORDS = setOf(
    "عامہ", "خاصہ", "عالیہ", "عالمیہ",
    "aama", "khasa", "aaliya", "aalmiya"
).map { stripArabicDiacritics(it.lowercase(Locale.ROOT)) }.toSet()

// Round 37 Area C (F8): the folded ordinal words as
// a set, for nameWordCount — bare ثاني/ثالث, the
// Urdu چہارم..دہم and Roman soum/chaharam counted
// as name words while only the definite Arabic
// forms were excluded.
internal val BOOK_VOLUME_ORDINAL_WORD_SET: Set<String> =
    BOOK_VOLUME_ORDINAL_WORDS.keys

// Round 33 Area C (P4-1): the folded ordinal words as
// one alternation, for the dedup-key strip — "جلد اول"
// and "جلد 1" are one volume and must share a key.
internal val BOOK_VOLUME_ORDINAL_PATTERN: String =
    BOOK_VOLUME_ORDINAL_WORDS.keys
        .sortedByDescending { it.length }
        .joinToString("|") { Regex.escape(it) }

/**
 * Round 33 Area C (P4-1): the ordinal-word volume in
 * [raw] — a volume word beside an ordinal word, either
 * order ("جلد اول" / "jild awwal" / "اول جلد"), or null.
 * The volume word must be present: a bare اول is a
 * darja/name word (عامہ اول), never a volume. Shared
 * by the stored side (boundedBookVolumeNumber, title
 * fallback) and the query side (requestedVolume) so
 * the two can never drift.
 * Round 34 Area C (F1): volume-word-first pairs win
 * over ordinal-first ones, and an ordinal completing
 * a darja phrase never counts — "عامہ اول جلد دوم"
 * (darja 1, volume 2) read volume 1 because the
 * left-to-right scan met اول+جلد before جلد+دوم;
 * "aama awwal jild doum" likewise.
 */
internal fun ordinalBookVolumeNumber(raw: String?): Int? {
    val clean = cleanNullTextOrNull(raw)?.trim() ?: return null
    val words = stripArabicDiacritics(
        normalizeUrduDigits(clean.lowercase(Locale.ROOT))
    ).split(Regex("[^\\p{L}\\p{N}]+"))
        .filter { it.isNotEmpty() }
    // Volume word first ("جلد دوم") — unambiguous.
    for (i in 0 until words.size - 1) {
        if (words[i] in BOOK_VOLUME_WORDS) {
            BOOK_VOLUME_ORDINAL_WORDS[words[i + 1]]
                ?.let { return it }
        }
    }
    // Ordinal first ("دوم جلد"), unless the ordinal
    // completes a darja phrase ("عامہ اول جلد" names
    // the stage, and the جلد after it is unnumbered).
    for (i in 0 until words.size - 1) {
        if (words[i + 1] in BOOK_VOLUME_WORDS &&
            (i == 0 || words[i - 1] !in DARJA_STAGE_WORDS)
        ) {
            BOOK_VOLUME_ORDINAL_WORDS[words[i]]
                ?.let { return it }
        }
    }
    return null
}

/**
 * Round 40 Area C (NEW10): an ordinal PAIR beside a
 * volume word — shipped خلاصۃالنحو حصہ اول و دوم is
 * volumes {1, 2} in one row, but only the first
 * ordinal parsed, so a حصہ دوم filter dropped it
 * and it sorted/deduped as plain volume 1. The pair
 * is a combined set like جلد 3/4: every number it
 * carries, never its first. Word-first form only
 * (the shipped shape); the volume word must name
 * it, so a darja pair (عامہ اول و دوم) is no volume.
 * An all-equal pair (حصہ اول و اول) is that single
 * volume, like the all-equal digit form — this
 * returns empty and the single parse stands.
 * Round 41 Area C (NEW4): the و is optional —
 * shipped تعلیمات قرآن حصہ اول دوم (no و) read
 * volume {1} alone. The volume word is still
 * required, so a bare اول دوم / darja pair names
 * no volume.
 */
internal fun ordinalPairBookVolumeNumbers(
    raw: String?
): Set<Int> {
    // Round 42 Area C (F12): ordinal LISTS and
    // RANGES beside a volume word, either order —
    // حصہ اول و دوم و سوم {1,2,3}, اول و دوم حصہ,
    // حصہ اول تا سوم {1,2,3}. The volume word must
    // name it (darja pairs stay no volume); an
    // all-equal list is that single volume (empty).
    // Round 46 Area C: a hyphen/dash between
    // ordinals is a RANGE like تا/to and the
    // digit form 1-3 — "part first-third" read
    // {1,3} while "first to third" read {1,2,3}.
    // Slash/comma/and stay list separators
    // ({1,3}), exactly the digit combined rule.
    val clean = cleanNullTextOrNull(raw)?.trim()
        ?: return emptySet()
    val folded = stripArabicDiacritics(
        normalizeUrduDigits(
            clean.lowercase(Locale.ROOT)
        )
    )
    // Words with their spans, so the separator
    // between two ordinals is judged, not lost
    // in the split.
    val wordRegex = Regex("[\\p{L}\\p{N}]+")
    val matches = wordRegex.findAll(folded).toList()
    val words = matches.map { it.value }
    fun separatorBetween(a: Int, b: Int): String {
        val lo = minOf(a, b)
        val hi = maxOf(a, b)
        return folded.substring(
            matches[lo].range.last + 1,
            matches[hi].range.first
        )
    }
    fun collect(from: Int, step: Int): Set<Int>? {
        val values = mutableListOf<Int>()
        var i = from
        var rangePending = false
        var previousOrdinalIndex = -1
        while (i in words.indices) {
            val word = words[i]
            val ordinal = BOOK_VOLUME_ORDINAL_WORDS[word]
            when {
                // Round 43 Area C: darja guard on the
                // reversed list — "aama awwal wa doum
                // jild" is darja 1 + volume 2, never
                // volumes {1, 2}; the ordinal that
                // completes the darja phrase stops
                // the collect.
                ordinal != null && step < 0 && i > 0 &&
                    words[i - 1] in DARJA_STAGE_WORDS ->
                    break
                ordinal != null -> {
                    // Round 47 Area C: minus
                    // VARIANTS are ranges too —
                    // U+2212 (first\u2212third read
                    // {1,3}), U+2010/U+2011/U+2012/
                    // U+2015 hyphens, U+FE63 and
                    // fullwidth U+FF0D.
                    val hyphenRange =
                        previousOrdinalIndex >= 0 &&
                            separatorBetween(
                                previousOrdinalIndex, i
                            ).any {
                                it == '-' || it == '–' ||
                                    it == '—' || it == '~' ||
                                    it == '\u2212' ||
                                    it == '\u2010' ||
                                    it == '\u2011' ||
                                    it == '\u2012' ||
                                    it == '\u2015' ||
                                    it == '\uFE63' ||
                                    it == '\uFF0D' ||
                                    // Round 48 Area C:
                                    // U+2043 hyphen bullet
                                    // is a range too.
                                    it == '\u2043' ||
                                    // Round 49 Area C:
                                    // the tilde family —
                                    // fullwidth U+FF5E,
                                    // wave dash U+301C,
                                    // swung dash U+2053,
                                    // tilde operator
                                    // U+223C — ranges
                                    // like '~' (first～
                                    // third read {1,3}).
                                    it == '\uFF5E' ||
                                    it == '\u301C' ||
                                    it == '\u2053' ||
                                    it == '\u223C' ||
                                    // Round 57
                                    // Area C (F3):
                                    // ⸺⸻⹀➖ range
                                    // like '-'.
                                    it == '\u2E3A' ||
                                    it == '\u2E3B' ||
                                    it == '\u2E40' ||
                                    it == '\u2796' ||
                                    // Round 58 Area C
                                    // (F5): ⸗ (2E17) /
                                    // ⸚ (2E1A) range
                                    // like '-'.
                                    it == '\u2E17' ||
                                    it == '\u2E1A' ||
                                    // Round 59 Area C
                                    // (F5): ˗ (02D7)
                                    // ranges like '-'.
                                    it == '\u02D7' ||
                                    // Round 60
                                    // Area C (F5):
                                    // ⊖∸⊝ range
                                    // like '-'.
                                    it == '\u2296' ||
                                    it == '\u2238' ||
                                    it == '\u229D' ||
                                    // Round 62
                                    // Area C (F5):
                                    // \u2A2A / \u2A29
                                    // range like
                                    // '-' (the
                                    // \u2A2A ordinal
                                    // range was
                                    // missing).
                                    it == '\u2A2A' ||
                                    it == '\u2A29'
                            }
                    if ((rangePending || hyphenRange) &&
                        values.isNotEmpty()
                    ) {
                        val lo = minOf(values.last(), ordinal)
                        val hi = maxOf(values.last(), ordinal)
                        if (hi - lo > 20) return null
                        values.addAll(lo..hi)
                    } else {
                        values.add(ordinal)
                    }
                    rangePending = false
                    previousOrdinalIndex = i
                    i += step
                }
                // Round 43 Area C: Roman/English
                // separators — "jild awwal wa doum",
                // "part first and second" read only
                // the first ordinal before.
                // Round 51 Area C (F1): ordinal
                // parity with the digit side —
                // حصہ اول اور دوم / "hissa awwal
                // aur doum" list like and/و, and
                // حصہ اول سے سوم / اول تک سوم /
                // "first till/until/thru third"
                // range like تا/to (the ordinal
                // side never got سے/اور when the
                // digit side did). A trailing تک
                // (اول سے سوم تک) simply ends the
                // collect, values already ranged.
                // Round 51 Area C (F1): reversed
                // collect meets the تک
                // postposition first (اول سے سوم
                // تک حصہ) — skip it, the range
                // behind it still collects.
                // Round 52 Area C (F1): the Roman
                // tak postposition likewise
                // (awwal se soum tak hissa).
                (word == "تک" || word == "tak") &&
                    step < 0 && values.isEmpty() ->
                    i += step
                // Round 53 Area C (F1): the
                // "se le kar" range phrase —
                // hissa awwal se le kar soum tak
                // ranged {1} alone (se set the
                // range, le broke the collect),
                // while its digit twin ranges
                // whole. The three-token phrase
                // (and le kar / lekar alone)
                // ranges like se; reversed, the
                // collect meets kar first and
                // jumps the whole phrase.
                // Round 54 Area C (F1): the
                // se-le-kar spellings — se leke /
                // سے لیکر, se le kr, se lay kar,
                // سے لے کے — range like se le kar
                // on the ordinal side too.
                (word == "kar" || word == "کر" ||
                    // Round 58 Area C (F13):
                    // le-ker reversed.
                    word == "ker" ||
                    // Round 60 Area C (F13):
                    // ley-ke reversed.
                    word == "ke") &&
                    step < 0 && values.isNotEmpty() &&
                    words.getOrNull(i - 1) in
                    // Round 62 Area C (F13):
                    // lai kar / lai kr
                    // reversed ranges too.
                    setOf(
                        "le", "لے", "lay", "ley",
                        "lai"
                    ) -> {
                    rangePending = true
                    i -= if (words.getOrNull(i - 2) in
                        setOf("se", "سے")
                    ) {
                        3
                    } else {
                        2
                    }
                }
                word in setOf("se", "سے") &&
                    step > 0 && values.isNotEmpty() &&
                    words.getOrNull(i + 1) in
                    // Round 60 Area C (F13):
                    // se ley kar / se lay kar
                    // range like se le kar.
                    setOf(
                        "le", "لے", "lay", "ley",
                        // Round 62 Area C
                        // (F13): se lai kar /
                        // se lai kr.
                        "lai"
                    ) &&
                    words.getOrNull(i + 2) in
                    setOf(
                        "kar", "کر", "kr", "ke",
                        "ker"
                    ) -> {
                    rangePending = true
                    i += 3
                }
                word in setOf(
                    "le", "لے", "lay", "ley",
                    // Round 62 Area C (F13):
                    // lai kar / lai kr range
                    // like le kar (lay kr /
                    // ley-kr already read
                    // through lay/ley + kr).
                    "lai"
                ) &&
                    step > 0 && values.isNotEmpty() &&
                    words.getOrNull(i + 1) in
                    // Round 55 Area C (F1):
                    // bare le ke ranges too.
                    // Round 58 Area C (F13):
                    // le-ker / se-ley-ke too.
                    setOf(
                        "kar", "کر", "kr", "کے", "ke",
                        "ker"
                    ) -> {
                    rangePending = true
                    i += 2
                }
                (word == "kr" || word == "کے" ||
                    // Round 55 Area C (F1):
                    // reversed le ke / lay kr.
                    word == "ke") &&
                    step < 0 && values.isNotEmpty() &&
                    words.getOrNull(i - 1) in
                    setOf(
                        "le", "لے", "lay", "ley",
                        "lai"
                    ) -> {
                    rangePending = true
                    i -= if (words.getOrNull(i - 2) in
                        setOf("se", "سے")
                    ) {
                        3
                    } else {
                        2
                    }
                }
                word in setOf(
                    "lekar", "لیکر", "leke",
                    // Round 55 Area C (F1):
                    // se lekr / سے لیکے.
                    "lekr", "لیکے",
                    // Round 56 Area C (F1):
                    // laykr / لےکے glued forms.
                    "laykr", "لےکے",
                    // Round 57 Area C (F1):
                    // laykar / layke glued.
                    "laykar", "layke",
                    // Round 58 Area C (F13):
                    // leker / leyke / leykar
                    // glued (se-leker meets
                    // se then this token).
                    "leker", "leyke", "leykar",
                    // Round 60 Area C (F13):
                    // layker / leykr glued.
                    "layker", "leykr",
                    // Round 63 Area C (F13):
                    // laikar / laike / laikr
                    // glued range too.
                    "laikar", "laike", "laikr"
                ) &&
                    values.isNotEmpty() -> {
                    rangePending = true
                    i += step
                }
                word in setOf(
                    "و", "wa", "and", "اور", "aur"
                ) && values.isNotEmpty() ->
                    i += step
                // Round 52 Area C (F1): "up" only
                // ranges as "up to" (part first up
                // to third) — a bare up is content.
                word == "up" && values.isNotEmpty() &&
                    (rangePending ||
                        words.getOrNull(i + step) ==
                        "to") -> {
                    rangePending = true
                    i += step
                }
                word in setOf(
                    "تا", "ta", "to", "سے", "se",
                    "تک", "till", "until", "thru",
                    "through",
                    // Round 52 Area C (F1): Roman
                    // tak (hissa awwal tak soum),
                    // Arabic إلى/حتى in folded form
                    // (الجزء الأول إلى الثالث), and
                    // upto range like till. Whole
                    // tokens only, so takleef (one
                    // token) never ranges.
                    "tak", "الی", "حتی", "upto"
                ) && values.isNotEmpty() -> {
                    rangePending = true
                    i += step
                }
                else -> break
            }
        }
        val distinct = values.toSet()
        return if (distinct.size >= 2) distinct else null
    }
    for (i in words.indices) {
        if (words[i] !in BOOK_VOLUME_WORDS) continue
        collect(i + 1, 1)?.let { return it }
        collect(i - 1, -1)?.let { return it }
    }
    return emptySet()
}

/**
 * Round 16 Area C (P3-2/P3-4): Urdu (۰-۹) and Arabic-Indic
 * (٠-٩) digits fold to ASCII. Query tokens, stored volumes
 * and the numeric-looking check must all meet on one digit
 * form — a lone "۵" never equalled the stored "5", and an
 * out-of-range "۹۹۹۹" slipped past looksNumeric (Java \\d is
 * ASCII-only) and displayed as a raw volume label.
 * Round 29 Area C (P3): fullwidth digits fold too — the
 * schedule day fields admitted them via Char.isDigit() and
 * then failed toIntOrNull() with a misleading error.
 * Round 51 Area C (F6): EVERY Unicode decimal digit (Nd
 * category) folds, not the three enumerated blocks —
 * جلد ३ (Devanagari) was no volume 3 while جلد ۳ was, and
 * Gurmukhi/Bengali/supplementary-plane digits likewise.
 * The name stays (callers everywhere); the semantics are
 * now all-Nd. The Arabic decimal separator ٫ (U+066B) and
 * fullwidth ． fold to '.' so a decimal volume
 * (جلد ۲٫۵ / ２．５) is judged whole, never truncated to
 * its integer part. The thousands separator ٬ (U+066C)
 * deliberately does NOT fold — its ASCII twin ',' is an
 * unsafe combined separator, never a grouping mark here.
 */
internal fun normalizeUrduDigits(raw: String): String =
    buildString(raw.length) {
        var index = 0
        while (index < raw.length) {
            val codePoint =
                Character.codePointAt(raw, index)
            index += Character.charCount(codePoint)
            when {
                Character.getType(codePoint) ==
                    Character.DECIMAL_DIGIT_NUMBER
                        .toInt() ->
                    append(
                        '0' + Character.digit(
                            codePoint, 10
                        )
                    )
                codePoint == 0x066B ||
                    codePoint == 0xFF0E ->
                    append('.')
                codePoint > 0xFFFF ->
                    appendCodePoint(codePoint)
                else -> append(codePoint.toChar())
            }
        }
    }

/**
 * Round 52 Area C (F6): volume-context digit fold —
 * No/Nl numerals name a volume too (جلد ² = 2,
 * جلد ① = 1, جلد Ⅻ = 12) while every Nd digit
 * already folded. Bounded judge: only an integral
 * numeric value in 0..999 folds (Character
 * .getNumericValue; fractions like ½ report -2
 * and stay whole, so جلد ½ is no volume, never
 * truncated to a digit). VOLUME context only —
 * the general keyword/search fold
 * (normalizeUrduDigits) deliberately does not
 * fold these, so a title's x² / ① marker keeps
 * its identity outside a volume phrase. The
 * fullwidth/U+2212 minus folds to '-' here too
 * (sign/range parity with the stamp judge).
 */
internal fun normalizeVolumeDigits(raw: String): String =
    buildString(raw.length) {
        val folded = normalizeUrduDigits(raw)
        var index = 0
        while (index < folded.length) {
            val codePoint =
                Character.codePointAt(folded, index)
            index += Character.charCount(codePoint)
            val type = Character.getType(codePoint)
            val numeric =
                Character.getNumericValue(codePoint)
            when {
                (type ==
                    Character.OTHER_NUMBER.toInt() ||
                    type ==
                    Character.LETTER_NUMBER.toInt()) &&
                    // Round 53 Area C (F9): the
                    // cap is the volume cap —
                    // ↀ (U+2180, Nl 1000) is
                    // volume 1000 like its digit
                    // twin, not no volume.
                    numeric in 0..MAX_BOOK_VOLUME ->
                    append(numeric.toString())
                // Round 58 Area C (F5): ➕
                // (2795) signs/lists like '+'.
                // Round 59 Area C (F5): ✚
                // (271A) / ⊕ (2295) too.
                codePoint == 0x2795 ||
                    codePoint == 0x271A ||
                    codePoint == 0x2295 ||
                    // Round 60 Area C (F5):
                    // ✜✛⨁ sign/list like '+'.
                    codePoint == 0x271C ||
                    codePoint == 0x271B ||
                    codePoint == 0x2A01 ||
                    // Round 61 Area C (F5):
                    // \u2214 / \u2A22 sign/list
                    // like '+'.
                    codePoint == 0x2214 ||
                    codePoint == 0x2A22 ||
                    // Round 62 Area C (F5):
                    // \u2A23-\u2A28 sign/list
                    // like '+'.
                    codePoint in 0x2A23..0x2A28 ||
                    // Round 63 Area C (F5):
                    // superscript/subscript/
                    // small/fullwidth plus
                    // (207A/208A/FE62/FF0B)
                    // sign/list like '+' —
                    // caps/manifest already
                    // read them, volume did
                    // not.
                    codePoint == 0x207A ||
                    codePoint == 0x208A ||
                    codePoint == 0xFE62 ||
                    codePoint == 0xFF0B ->
                    append('+')
                codePoint == 0xFF0D ||
                    codePoint == 0x2212 ||
                    // Round 55 Area C (F3): the
                    // small-form minus ﹣ (U+FE63)
                    // and en-dash – (U+2013) sign
                    // like '-' — bahar ﹣ 2 /
                    // jild ﹣ 2 / – 2 jild is no
                    // volume, never volume 2.
                    codePoint == 0xFE63 ||
                    codePoint == 0x2013 ||
                    // Round 56 Area C (F3): the
                    // rest of the minus family —
                    // hyphen U+2010, non-breaking
                    // hyphen U+2011, figure dash
                    // U+2012, em dash U+2014,
                    // horizontal bar U+2015,
                    // small em dash U+FE58 and
                    // hyphen bullet U+2043 sign
                    // like '-' spaced (jild — 2
                    // is no volume) and range
                    // like it glued (3—5).
                    codePoint == 0x2010 ||
                    codePoint == 0x2011 ||
                    codePoint == 0x2012 ||
                    codePoint == 0x2014 ||
                    codePoint == 0x2015 ||
                    codePoint == 0xFE58 ||
                    codePoint == 0x2043 ||
                    // Round 53 Area C (F9): the
                    // superscript/subscript minus
                    // signs like '-' in every
                    // position — ⁻2 beside a
                    // volume word is no volume,
                    // exactly like -2.
                    codePoint == 0x207B ||
                    codePoint == 0x208B ||
                    // Round 57 Area C (F3):
                    // ⸺ (2E3A) / ⸻ (2E3B) /
                    // ⹀ (2E40) / ➖ (2796) /
                    // soft hyphen (00AD) sign
                    // and range like '-'.
                    codePoint == 0x2E3A ||
                    codePoint == 0x2E3B ||
                    codePoint == 0x2E40 ||
                    codePoint == 0x2796 ||
                    codePoint == 0x00AD ||
                    // Round 58 Area C (F5):
                    // ⸗ (2E17) / ⸚ (2E1A)
                    // sign and range like '-'.
                    codePoint == 0x2E17 ||
                    codePoint == 0x2E1A ||
                    // Round 59 Area C (F5):
                    // ˗ (02D7) signs/ranges.
                    codePoint == 0x02D7 ||
                    // Round 60 Area C (F5):
                    // ⊖∸⊝ sign/range like '-'.
                    codePoint == 0x2296 ||
                    codePoint == 0x2238 ||
                    codePoint == 0x229D ||
                    // Round 61 Area C (F5):
                    // \u2A2A sign/range.
                    codePoint == 0x2A2A ||
                    // Round 62 Area C (F5):
                    // \u2A29 sign/range.
                    codePoint == 0x2A29 ->
                    append('-')
                // Round 53 Area C (F9): decimal
                // dot variants fold to '.' in
                // volume context — جلد 2․5 /
                // 2。5 / 2·5 truncated to
                // volume 2 while جلد 2.5 is no
                // volume. Judged whole now.
                codePoint == 0x2024 ||
                    codePoint == 0x3002 ||
                    codePoint == 0x00B7 ||
                    // Round 54 Area C (F8):
                    // ﹒ (U+FE52), ｡ (U+FF61)
                    // and ・ (U+30FB) are decimal
                    // dots in volume context —
                    // جلد 2﹒5 truncated to 2.
                    codePoint == 0xFE52 ||
                    codePoint == 0xFF61 ||
                    codePoint == 0x30FB ||
                    // Round 55 Area C (F8):
                    // ‧ (U+2027), ･ (U+FF65) and
                    // ⸱ (U+2E31) are decimal dots
                    // in volume context too.
                    codePoint == 0x2027 ||
                    codePoint == 0xFF65 ||
                    codePoint == 0x2E31 ||
                    // Round 56 Area C (F3):
                    // ⋅ (U+22C5), ∙ (U+2219) and
                    // ⸳ (U+2E33) are decimal dots
                    // in volume context too
                    // (٫ U+066B already folds in
                    // normalizeUrduDigits).
                    codePoint == 0x22C5 ||
                    codePoint == 0x2219 ||
                    codePoint == 0x2E33 ||
                    // Round 57 Area C (F3):
                    // • (2022) / · (0387) /
                    // ⸰ (2E30) / ⸲ (2E32) are
                    // decimal dots too.
                    codePoint == 0x2022 ||
                    codePoint == 0x0387 ||
                    codePoint == 0x2E30 ||
                    codePoint == 0x2E32 ||
                    // Round 58 Area C (F5):
                    // ∘ (2218) / ᛫ (16EB) /
                    // ‣ (2023) / ⸮ (2E2E) are
                    // decimal dots too.
                    codePoint == 0x2218 ||
                    codePoint == 0x16EB ||
                    codePoint == 0x2023 ||
                    codePoint == 0x2E2E ||
                    // Round 59 Area C (F5):
                    // ᛬ ᛭ (16EC/D), ⁛ ⁜ ⁞
                    // (205B/C/E) and ⸭
                    // (2E2D) are decimal
                    // dots too.
                    codePoint == 0x16EC ||
                    codePoint == 0x16ED ||
                    codePoint == 0x205B ||
                    codePoint == 0x205C ||
                    codePoint == 0x205E ||
                    codePoint == 0x2E2D ||
                    // Round 60 Area C (F5):
                    // ⁝⁚ᛪ are decimal dots too.
                    codePoint == 0x205D ||
                    codePoint == 0x205A ||
                    codePoint == 0x16EA ||
                    // Round 61 Area C (F5):
                    // \u0701 / \u0702 dots.
                    codePoint == 0x0701 ||
                    codePoint == 0x0702 ->
                    append('.')
                // Round 59 Area C (F5): the
                // exponent twins ᴱ (1D31),
                // ⒠ (24A0) and ⓔ (24D4)
                // read as e, like ₑ/ᵉ/ℯ/ⅇ
                // on the caps/manifest side.
                codePoint == 0x1D31 ||
                    codePoint == 0x24A0 ||
                    codePoint == 0x24D4 ||
                    // Round 60 Area C (F5):
                    // ᴇ (1D07) / ℮ (212E).
                    codePoint == 0x1D07 ||
                    codePoint == 0x212E ||
                    // Round 61 Area C (F5):
                    // \u24BA exponent.
                    codePoint == 0x24BA ||
                    // Round 62 Area C (F5):
                    // \u2091 exponent parity —
                    // the caps/manifest side
                    // already read ₑ as e,
                    // volume did not (جلد
                    // 2ₑ1 was no volume 20).
                    // \u24E0 (circled q) and
                    // \u1D4A (schwa) are NOT
                    // e and stay whole
                    // (owner decision).
                    codePoint == 0x2091 ||
                    // Round 63 Area C (F5):
                    // \u1D49 / \u212F /
                    // \u2147 / \uFF45 /
                    // \uFF25 exponent parity
                    // — caps/manifest read
                    // them as e, volume did
                    // not (جلد 2\u1D491 was
                    // no volume 20).
                    codePoint == 0x1D49 ||
                    codePoint == 0x212F ||
                    codePoint == 0x2147 ||
                    codePoint == 0xFF45 ||
                    codePoint == 0xFF25 ||
                    // Round 64 Area C (F11):
                    // the mathematical small
                    // e forms (1D41E/1D452/
                    // 1D486/1D4BA/1D4EE/
                    // 1D522/1D556/1D58A/
                    // 1D5BE/1D5F2/1D626/
                    // 1D65A/1D68E) read as
                    // e — caps/manifest
                    // parity too. \u24E0 /
                    // \u1D4A stay NOT e
                    // (owner guards).
                    codePoint == 0x1D41E ||
                    codePoint == 0x1D452 ||
                    codePoint == 0x1D486 ||
                    codePoint == 0x1D4BA ||
                    codePoint == 0x1D4EE ||
                    codePoint == 0x1D522 ||
                    codePoint == 0x1D556 ||
                    codePoint == 0x1D58A ||
                    codePoint == 0x1D5BE ||
                    codePoint == 0x1D5F2 ||
                    codePoint == 0x1D626 ||
                    codePoint == 0x1D65A ||
                    codePoint == 0x1D68E ->
                    append('e')
                codePoint > 0xFFFF ->
                    appendCodePoint(codePoint)
                else -> append(codePoint.toChar())
            }
        }
    }

// Round 34 Area C (F3): the whole field is one ordinal
// word ("دوم" / "doum" / "الأول") — that volume. Two
// words ("عامہ اول") are a darja phrase, never this.
private fun bareOrdinalVolumeField(clean: String): Int? {
    val words = stripArabicDiacritics(clean.lowercase(Locale.ROOT))
        .split(Regex("[^\\p{L}\\p{N}]+"))
        .filter { it.isNotEmpty() }
    return if (words.size == 1) {
        BOOK_VOLUME_ORDINAL_WORDS[words[0]]
    } else {
        null
    }
}

// Round 35 Area C (F4): a COMBINED volume field
// ("3/4", "جلد 5/6/7", "1-8", "01 تا 08" — 9 real
// rows) is a label naming SEVERAL volumes, never one
// fake single volume. The prefix capture read only
// the first number, so the card showed "Jild 3" for
// a combined 3+4, a jild-4 filter excluded it, and
// import canonicalized the range away for good.
// Like a decimal volume (Round 28) it is judged
// whole: no single volumeNumber, the original text
// is preserved, and the volume filter matches any
// of its numbers when they parse safely (slash list
// = exactly those; one hyphen/تا range = every
// volume between). Anything else (mixed separators,
// decimals, out-of-range) is an unnumbered label.
//
// Round 49 Area C: ONE digit range-separator set —
// the hyphen family the ordinal parse already reads
// (U+2212 minus, U+2010/U+2011/U+2012/U+2015,
// U+FE63, fullwidth U+FF0D, U+2043) and the tilde
// family ('~', fullwidth U+FF5E, wave U+301C, swung
// U+2053, tilde operator U+223C) beside -/–/—/تا.
// جلد 3~5 and جلد 3−5 read as the single volume 3
// (the prefix capture) while جلد 3-5 read {3,4,5}.
// Every digit combined judge (safe / like / equal /
// unsafe key / phrase extractor / dedup strip)
// reads this one pattern, so they cannot drift.
// Round 50 Area C (F1): WORD range separators
// join the digit pattern — "جلد 3 to 5" /
// "3 ta 5" / "3 se 5" / "3 سے 5" carried no
// combined set (only تا was known), so the
// prefix capture took volume 3 and import
// canonicalised the range to "3" for good,
// while the ordinal twin "first to third"
// already ranged. List separators and/&/+
// ("3 and 4" / "3 & 4" / "3+4") name exactly
// those volumes, like the slash list and the
// ordinal "first and second". The volume word
// still must name the phrase in a title/query
// (the extractor guard), so a legit title's
// "and"/"+" away from a volume word is never
// a volume range; a digit must follow the
// separator, so "jild 3 and counting" and
// "jild 3 today 5" stay single volume 3.
// Round 51 Area C (F1): تک is a range
// separator between digits (جلد 3 تک 5) and a
// postposition after one (جلد 3 سے 5 تک, the
// trailing strip in combinedVolumeBody);
// till/until/thru/through range like to;
// اور/aur/و list like and (جلد 3 اور 4,
// "jild 3 aur 4" collapsed to volume 3 and
// import canonicalised the list away); the
// semicolon family ;/؛/； lists in volume
// context (جلد 3;4 — unambiguous, unlike the
// comma, which stays unsafe). The same
// guards hold: volume word names the phrase
// in a title/query, a digit must follow the
// separator ("jild 3 and counting", "jild 3
// till further notice" stay single).
internal const val BOOK_VOLUME_PUNCT_RANGE_SEPARATOR_PATTERN =
    "-|–|—|~|\\uFF5E|\\u301C|\\u2053|\\u223C|" +
        "\\u2212|\\u2010|\\u2011|\\u2012|\\u2015|" +
        // Round 53 Area C (F1): the "se le
        // kar" range phrase, longest first
        // before bare سے/se — جلد 3 سے لے کر
        // 5 تک / "jild 3 se le kar 5 tak"
        // collapsed to volume 3 and import
        // canonicalised the range away, while
        // جلد 3 سے 5 تک ranged whole. A digit
        // must still follow the separator.
        "\\uFE63|\\uFF0D|\\u2043|" +
        // Round 58 Area C (F5): ⸗/⸚ range
        // between digits like '-'.
        "\\u2E17|\\u2E1A|\\u02D7|" +
        // Round 60 Area C (F5): ⊖∸⊝
        // range between digits.
        "\\u2296|\\u2238|\\u229D|" +
        // Round 61 Area C (F5): \u2A2A
        // range between digits.
        "\\u2A2A|" +
        // Round 62 Area C (F5): \u2A29
        // range between digits.
        "\\u2A29"

// Round 52-56 Area C (F1) root fix: the WORD
// range separators as their own pattern, so
// the bare title/query phrase ("Bahar 3 tak 5",
// "Bahar 3 se le kar 5 tak" — no volume word)
// extracts through the same table the field
// form reads. Punctuation ranges stay
// volume-word-gated (a bare "2020-2024" year
// span is never a volume range); a word range
// between two bounded volumes names the range
// by itself, exactly as the field form does.
internal const val BOOK_VOLUME_WORD_RANGE_SEPARATOR_PATTERN =
    "سے\\s+لے\\s*کر|سے\\s+لي\\s*كر|" +
        // Round 54 Area C (F1): سے لیکر /
        // سے لے کے beside سے لے کر.
        "سے\\s+لیکر|سے\\s+لے\\s+کے|" +
        // Round 55 Area C (F1): سے لیکے.
        "سے\\s+لیکے|لیکے|" +
        // Round 56 Area C (F1): سے لےکے /
        // bare لےکے glued forms.
        "سے\\s+لےکے|لےکے|" +
        // Round 51 Area C (F1) root fix:
        // Devanagari से/तक (and ले कर kin)
        // range like سے/تک — the digit
        // scripts folded (جلد ३) but the
        // separator words did not, so
        // "جلد ३ से ५ तक" read no range
        // while its Urdu-script twin did.
        "से\\s+ले\\s*कर|से\\s+लेकर|" +
        "से\\s+ले\\s+के|ले\\s*कर|लेकर|" +
        "ले\\s+के|से|तक|" +
        "لے\\s*کر|لے\\s+کے|لیکر|تا|سے|تک|" +
        // Round 52 Area C (F1): Arabic إلى/حتى
        // (raw + folded الى/حتی spellings) and
        // Roman tak / up to / upto range like
        // تک/till — المجلد 3 إلى 5, "jild 3 tak
        // 5", "volume 3 up to 5" collapsed to
        // volume 3. The digit that must follow
        // the separator guards takleef ("jild 3
        // takleef 5": tak is followed by leef,
        // never a digit, so no range forms).
        "إلى|الى|حتى|حتی|" +
        // Round 54 Area C (F1): se leke /
        // se le kr / se lay kar spellings.
        // Round 55 Area C (F1): se-le-kar /
        // se le-kar / se le ke / se lay kr /
        // se lekr, and bare le ke / lekr.
        "(?i:se[\\s-]+le[\\s-]*kar|" +
        "se\\s+le\\s*kar|se\\s+leke|" +
        "se\\s+le\\s+kr|se\\s+le\\s+ke|" +
        "se\\s+lay\\s+kar|se\\s+lay\\s+kr|" +
        "se\\s+lekr|" +
        // Round 56 Area C (F1): se lay ke /
        // se-lay-kr, and bare lay ke /
        // le-kar / le-ke / lay-kr / laykr.
        "se\\s+lay\\s+ke|se[\\s-]+lay[\\s-]+kr|" +
        "le\\s*kar|leke|le\\s+kr|le\\s+ke|" +
        "le-kar|le-ke|lay-kr|laykr|" +
        "lay\\s+kar|lay\\s+ke|lekar|lekr|" +
        // Round 57 Area C (F1): laykar /
        // layke / se laykar / se layke /
        // se-lay-ke / se-le-ke / se-le-kr /
        // se-lay-kar / bare lay-kar /
        // lay-ke / le-kr range like
        // se le kar (digit must follow).
        "se\\s+laykar|se\\s+layke|" +
        "se-lay-ke|se-le-ke|se-le-kr|" +
        "se-lay-kar|lay-kar|lay-ke|" +
        "le-kr|laykar|layke|" +
        // Round 58 Area C (F13): leker /
        // layker already above, leyke /
        // leykar, se-leker / se-layker /
        // se leker, lay-kr, le-ker and
        // se-ley-ke range like se le kar
        // (digit must still follow).
        "se-leker|se-layker|se\\s+leker|" +
        "se-ley-ke|se\\s+ley\\s+ke|" +
        "lay-kr|le-ker|ley\\s+kar|" +
        "ley\\s+ke|leker|leyke|leykar|" +
        // Round 59 Area C (F13):
        // se-leykar / se leykar /
        // ley-kar range like se le kar
        // (digit must still follow).
        "se-leykar|se\\s+leykar|ley-kar|" +
        // Round 60 Area C (F13):
        // layker / leykr / se leykr /
        // se-lekar / se-layke /
        // se-leyke / ley-ke / se ley kar
        // range like se le kar (digit
        // must still follow).
        "se\\s+ley\\s+kar|se\\s+leykr|" +
        "se-lekar|se-layke|se-leyke|" +
        "ley-ke|layker|leykr|" +
        // Round 61 Area C (F13):
        // ley kr / se ley kr /
        // lay-ker / ley-ker / lai kar
        // range like se le kar (digit
        // must still follow).
        "se\\s+ley\\s+kr|ley\\s+kr|" +
        "lay-ker|ley-ker|lai\\s+kar|" +
        "se\\s+lai\\s+kar|" +
        // Round 62 Area C (F13):
        // lai kr / lay kr / lai-kar /
        // ley-kr range like se le kar
        // (digit must still follow).
        "se\\s+lai\\s+kr|lai\\s+kr|" +
        "se\\s+lay\\s+kr|lay\\s+kr|" +
        "lai-kar|ley-kr|" +
        "se\\s+lai-kar|se\\s+ley-kr|" +
        // Round 63 Area C (F13):
        // lai-kr / se-lai-kr / lai ke /
        // se lai ke / laikar / laike /
        // laikr / lai-ker range like
        // se le kar (digit must still
        // follow).
        "se-lai-kr|lai-kr|lai-ker|" +
        // Round 64 Area C (F11):
        // se-lai-ker / se-lai-kar and
        // the spaced se lai ker range
        // like se le kar (digit must
        // still follow).
        "se-lai-ker|se-lai-kar|" +
        "se\\s+lai\\s+ker|" +
        "se\\s+lai\\s+ke|lai\\s+ke|" +
        "se\\s+laikar|se\\s+laike|" +
        "se\\s+laikr|laikar|laike|" +
        "laikr|" +
        // Round 52 Area C (F1) root fix:
        // longest first — "tak" before its
        // prefix "ta". Alternation order
        // let "ta" claim the head of "tak"
        // wherever no digit/boundary after
        // the separator forced a backtrack
        // (the unsafe-key replace keyed
        // "3 tak 5 wa 7" as "3-k5/7", never
        // meeting its "3-5/7" twin).
        "to|tak|ta|se|till|until|through|thru|" +
        "up\\s+to|upto)"

// The full range pattern: punctuation family
// (above) plus the word family — one table
// every combined judge reads, as before.
internal const val BOOK_VOLUME_RANGE_SEPARATOR_PATTERN =
    BOOK_VOLUME_PUNCT_RANGE_SEPARATOR_PATTERN + "|" +
        BOOK_VOLUME_WORD_RANGE_SEPARATOR_PATTERN
internal const val BOOK_VOLUME_LIST_SEPARATOR_PATTERN =
    "/|&|\\+|\\uFF06|\\uFF0B|;|\\u061B|\\uFF1B|" +
        // Round 60 Area C (F13): † * ×
        // ÷ _ ^ # @ = \\ list exactly
        // their numbers (・/‣ fold via
        // foldVolumeListSeparators).
        "\\u2020|\\*|\\u00D7|\\u00F7|_|" +
        "\\^|#|@|=|\\\\|" +
        // Round 61 Area C (F13): ! ? $ %
        // list exactly their numbers
        // (the ASCII comma stays
        // unsafe, as before).
        "!|\\?|\\$|%|" +
        // Round 62 Area C (F13): < >
        // and backtick list exactly
        // their numbers. ~ stays a
        // RANGE (3~5 is {3,4,5}), and
        // the ASCII comma stays
        // unsafe, as before.
        "<|>|`|" +
        // Round 63 Area C (F13):
        // fullwidth ＜＞｀ (FF1C/FF1E/
        // FF40), small ﹤﹥ (FE64/FE65),
        // fullwidth ！？＄％ and ‡
        // (2021) list exactly their
        // numbers. ~ stays a RANGE
        // and the ASCII comma stays
        // unsafe, as before.
        "\\uFF1C|\\uFF1E|\\uFF40|" +
        "\\uFE64|\\uFE65|\\uFF01|" +
        "\\uFF1F|\\uFF04|\\uFF05|" +
        "\\u2021|" +
        // Round 64 Area C (F11):
        // fullwidth ＊＃＠＝＼＞＿
        // (FF0A/FF03/FF20/FF1D/
        // FF3C/FF3E/FF3F) list
        // exactly their numbers.
        // ~ stays a RANGE and the
        // ASCII comma stays unsafe,
        // as before.
        "\\uFF0A|\\uFF03|\\uFF20|" +
        "\\uFF1D|\\uFF3C|\\uFF3E|" +
        "\\uFF3F|" +
        // Round 58 Area C (F13): | and :
        // list exactly their numbers
        // (jild 3 | 4 / jild 3: 4), and
        // the Arabic comma ، lists like
        // the semicolon — it is no decimal
        // mark (٫ is), so جلد 3،4 names
        // {3,4} whole. Round 58 (F5):
        // ➕ (2795) lists like +.
        "\\||:|\\u060C|\\u2795|" +
        // Round 52 Area C (F1): digit wa lists
        // like و/and ("jild 3 wa 4").
        "اور|و|(?i:and|aur|wa)"
internal const val BOOK_VOLUME_COMBINED_SEPARATOR_PATTERN =
    BOOK_VOLUME_LIST_SEPARATOR_PATTERN + "|" +
        BOOK_VOLUME_RANGE_SEPARATOR_PATTERN

// Round 59 Area C (F13): • · 、 。
// list exactly their numbers between
// two real volumes (jild 3•4 / 3·4 /
// 3、4 / 3。4 name {3,4}), like the
// slash list. They stay decimal dots
// beside a zero (جلد 2•0 is volume 2,
// the Round 57 integral-decimal rule)
// — only a pair of volumes in range
// folds to the slash form, before
// the dot fold can claim it.
internal fun foldVolumeListSeparators(
    raw: String
): String = Regex(
    // Round 60 Area C (F13): ・ (30FB)
    // and ‣ (2023) list between two
    // real volumes like • · 、 。,
    // decimal beside a zero.
    "(\\d+)\\s*[\u2022\u00B7\u3001\u3002\u30FB\u2023]" +
        "\\s*(?=(\\d+))"
).replace(raw) { match ->
    val lo = match.groupValues[1].toIntOrNull()
    val hi = match.groupValues[2].toIntOrNull()
    if (lo != null && hi != null &&
        lo in 1..MAX_BOOK_VOLUME &&
        hi in 1..MAX_BOOK_VOLUME
    ) {
        "$lo/"
    } else {
        match.value
    }
}

private fun combinedVolumeNormalize(
    clean: String
): String = normalizeVolumeDigits(
    foldVolumeListSeparators(
        normalizeUrduDigits(clean)
    )
)

private fun combinedVolumeBody(clean: String): String {
    var body = clean.replace(
        // Round 39 Area C (F6): جلد نمبر 3/4 strips
        // its word + نمبر like جلد 3/4 does.
        Regex(
            "(?i)^(?:$BOOK_VOLUME_WORD_PATTERN)" +
                BOOK_VOLUME_WORD_NUMBER_GAP
        ),
        ""
    ).trim()
    // Round 36 Area C (C4): real titles/fields wrap
    // the combined numbers in parentheses —
    // "جلد-(3/4)" (فتاویٰ امجدیہ), "(3/4)".
    // The parens are wrapping, not part of the label.
    body = body.removeSurrounding("(", ")").trim()
    // Round 37 Area C (F5): the volume word may also
    // TRAIL the numbers in the field ("3/4 جلد") —
    // that read as no combined volume at all, while
    // the word-first twin parsed. Strip a trailing
    // volume word, then any parens it was hiding
    // ("(3/4) جلد" / "(3/4 جلد)").
    // Round 38 Area C (NEW-4): the reversed word
    // pattern, so a glued Latin word ("3/4jild")
    // strips like the spaced/Urdu forms.
    body = body.replace(
        Regex(
            "(?i)[\\s\\-_:]*" +
                "(?:$BOOK_VOLUME_REVERSED_WORD_PATTERN)$"
        ),
        ""
    ).trim().removeSurrounding("(", ")").trim()
    // Round 51 Area C (F1): the تک postposition
    // trails a range ("3 سے 5 تک", "(3 سے 5) تک",
    // "(3 سے 5 تک)") — strip it (digit/paren
    // before it only, so a bare تک label keeps
    // its text) and any parens it was hiding,
    // or the anchored body match fails and the
    // prefix capture collapses the range to 3.
    // Round 52 Area C (F1): the Roman tak
    // postposition trails likewise ("jild 3 se
    // 5 tak"); the letter lookahead guards
    // takleef.
    body = body.replace(
        Regex("(?i)(?<=[\\d)])\\s*(?:تک|तक|tak(?![a-z]))$"),
        ""
    ).trim().removeSurrounding("(", ")").trim()
        .replace(
            Regex(
                "(?i)(?<=[\\d)])\\s*(?:تک|तक|tak(?![a-z]))$"
            ),
            ""
        )
        .trim()
    return body
}

internal fun combinedBookVolumeNumbers(raw: String?): Set<Int> {
    val clean = cleanNullTextOrNull(raw)?.trim() ?: return emptySet()
    val body = combinedVolumeBody(combinedVolumeNormalize(clean))
    if (!body.matches(
            Regex(
                "^\\d+(?:\\s*(?:" +
                    BOOK_VOLUME_COMBINED_SEPARATOR_PATTERN +
                    ")\\s*\\d+)+$"
            )
        )
    ) return emptySet()
    val values = Regex("\\d+").findAll(body)
        .mapNotNull { it.value.toIntOrNull() }.toList()
    if (values.size < 2 ||
        values.any { it !in 1..MAX_BOOK_VOLUME }
    ) return emptySet()
    val separators = Regex(
        BOOK_VOLUME_COMBINED_SEPARATOR_PATTERN
    ).findAll(body)
        .map { it.value }.toList()
    // Round 50 Area C (F1): an all-list phrase
    // (slash/and/&/+) is exactly its numbers; a
    // single range separator spans; mixed
    // list+range stays unsafe, like slash+hyphen.
    val listSeparators = setOf(
        "/", "&", "+", "\uFF06", "\uFF0B", "and",
        // Round 51 Area C (F1): اور/aur/و and
        // the semicolon family list exactly
        // their numbers, like and/slash.
        ";", "\u061B", "\uFF1B", "اور", "و", "aur",
        // Round 52 Area C (F1): wa lists.
        "wa",
        // Round 58 Area C (F13/F5): | / :
        // / ، / ➕ list exactly.
        "|", ":", "\u060C", "\u2795",
        // Round 60 Area C (F13).
        "\u2020", "*", "\u00D7",
        "\u00F7", "_", "^", "#", "@",
        "=", "\\",
        // Round 61 Area C (F13).
        "!", "?", "$", "%",
        // Round 62 Area C (F13).
        "<", ">", "`"
    )
    return when {
        separators.all {
            it.lowercase(Locale.ROOT) in listSeparators
        } ->
            values.toSet().takeIf { it.size >= 2 } ?: emptySet()
        separators.size == 1 && values.size == 2 -> {
            val lo = minOf(values[0], values[1])
            val hi = maxOf(values[0], values[1])
            if (hi > lo) (lo..hi).toSet() else emptySet()
        }
        else -> emptySet()
    }
}

// Round 36 Area C (C2): a combined-LOOKING phrase whose
// numbers do not parse safely — mixed separators
// ("جلد 3-5/7", "3-4-5"), a decimal part ("3/4.5"), a
// comma list ("3,4"), an out-of-range part
// ("جلد 3/1001") — is still a combined label, never
// its first number. Round 35 made the SAFE combined
// forms unnumbered, but these fell through to the
// prefix capture and read as volume 3 everywhere
// (bounded/title/query/dedup), and normalizeBookVolume
// canonicalized "جلد 3/1001" to "3", destroying the
// label at import. Detection is shape-only: a number,
// a separator, another number (decimals allowed in the
// parts), optionally parenthesized, after an optional
// volume word in the field form.
// Round 40 Area C (NEW3): the Arabic comma ،
// (U+060C) is a combined separator exactly like the
// ASCII comma — shipped titles جلد-3،4 / جلد-1،2 /
// حصہ-1،2 read as the single first volume, the
// volume filter dropped them for volume 4/2, and
// dedup stranded the ،4 tail. Same safe/unsafe
// decision as ASCII: comma lists (either comma)
// are UNSAFE combined labels, never safe sets.
private val COMBINED_LIKE_BODY = Regex(
    "^\\(?\\s*-?\\d+(?:\\.\\d+)?" +
        "(?:\\s*(?:" +
        BOOK_VOLUME_COMBINED_SEPARATOR_PATTERN +
        "|,|،)\\s*-?\\d+(?:\\.\\d+)?)+\\)?$"
)

internal fun isCombinedLikeBookVolume(raw: String?): Boolean {
    val clean = cleanNullTextOrNull(raw)?.trim() ?: return false
    val body = combinedVolumeBody(combinedVolumeNormalize(clean))
    return COMBINED_LIKE_BODY.matches(body)
}

// Round 36 Area C (C2) decision, explicit: an
// all-equal combined phrase ("3/3", "3-3", "3 تا 3")
// names ONE volume — that volume. It canonicalizes
// to the plain number, filters/sorts/dedups as it,
// exactly like "جلد 3". (combinedBookVolumeNumbers
// stays empty for it: it is not several volumes.)
private fun equalCombinedVolumeNumber(raw: String?): Int? {
    val clean = cleanNullTextOrNull(raw)?.trim() ?: return null
    val body = combinedVolumeBody(combinedVolumeNormalize(clean))
    if (!body.matches(
            Regex(
                "^\\d+(?:\\s*(?:" +
                    BOOK_VOLUME_COMBINED_SEPARATOR_PATTERN +
                    "|,|،)\\s*\\d+)+$"
            )
        )
    ) return null
    val values = Regex("\\d+").findAll(body)
        .mapNotNull { it.value.toIntOrNull() }.toList()
    if (values.size < 2) return null
    val only = values.toSet().singleOrNull() ?: return null
    return only.takeIf { it in 1..MAX_BOOK_VOLUME }
}

// Round 36 Area C (C2): the dedup identity of an
// UNSAFE combined label — its normalized body
// ("3-5/7" vs "3/1001" stay distinct books), or null
// when [raw] is not combined-like / is safe-combined /
// is the all-equal single volume above.
internal fun unsafeCombinedBookVolumeKey(raw: String?): String? {
    if (!isCombinedLikeBookVolume(raw)) return null
    if (combinedBookVolumeNumbers(raw).isNotEmpty()) return null
    if (equalCombinedVolumeNumber(raw) != null) return null
    val clean = cleanNullTextOrNull(raw)?.trim() ?: return null
    // Round 42 Area C (F21): separator/number
    // variants key as one label — en/em-dash and
    // تا as hyphen, Arabic comma as ASCII, leading
    // zeros and integral decimals (03 / 3.0) as the
    // plain number.
    // Round 49 Area C: the whole range-separator
    // family keys as hyphen (3~5/7 == 3-5/7).
    // Round 58 Area C (F13): ، is a safe
    // list separator now, so a mixed
    // label keys it as slash below, never
    // as the unsafe ASCII comma.
    val body = combinedVolumeBody(
        combinedVolumeNormalize(clean)
    )
        // Round 50 Area C (F1): list separators
        // (and/&/+) key as slash, word ranges
        // (to/ta/se/سے) as hyphen, like their
        // punctuation twins.
        // Round 53 Area C (F1): separators
        // replace BEFORE the space strip —
        // "3 se le kar 5/7" lost its spaces
        // first and keyed "3se-5/7", never
        // meeting its "3-5/7" twin.
        .replace(
            Regex(BOOK_VOLUME_LIST_SEPARATOR_PATTERN),
            "/"
        )
        .replace(
            // Round 52 Area C (F1) root fix:
            // a word separator must not be
            // followed by a letter — the
            // bare replace let a prefix
            // alternative claim part of a
            // longer separator word ("ta"
            // inside "tak" stranded the k).
            // The body is combined-like, so
            // a real separator is followed
            // by a space or a digit part.
            Regex(
                BOOK_VOLUME_RANGE_SEPARATOR_PATTERN +
                    "(?![a-zA-Z\\u0600-\\u06FF" +
                    "\\u0900-\\u097F])"
            ),
            "-"
        )
        .replace(Regex("\\s+"), "")
    return Regex("-?\\d+(?:\\.\\d+)?")
        .replace(body) { match ->
            val text = match.value
            val value = text.toDoubleOrNull()
            if (value != null && value.isFinite() &&
                value == value.toLong().toDouble()
            ) {
                value.toLong().toString()
            } else text
        }
        .takeIf { it.isNotEmpty() }
}

// Round 37 Area C (F5): ONE combined-phrase
// extractor, both orders, for query / title / field
// / dedup. Detection (titleHasCombinedLikeBookVolume)
// already knew the reversed order ("3/3 جلد"), but
// every EXTRACTION was word-first only: "jild 3/3"
// was volume 3 while "3/3 jild" / "3-3 جلد" read
// null, "pehli 3/3 jild" had no first-count, a
// reversed title deduped on its stranded digits
// ("33" / "357" in the base, no twin), and a
// reversed field was not combined at all. Returns
// the phrase BODY ("3/4", "(3-5/7)") of the first
// volume-word combined phrase, word-first winning
// over reversed (the old extraction precedence), or
// null. The volume word must name it, so an ordinary
// number range ("2020-2024") never counts.
internal fun combinedLikePhraseBody(text: String?): String? {
    val clean = cleanNullTextOrNull(text)?.trim() ?: return null
    val normalized = combinedVolumeNormalize(clean)
    val body = "-?\\d+(?:\\.\\d+)?" +
        "(?:\\s*(?:" +
        BOOK_VOLUME_COMBINED_SEPARATOR_PATTERN +
        "|,|،)\\s*-?\\d+(?:\\.\\d+)?)+"
    // Round 51 Area C (F1): the تک postposition
    // rides in the capture ("جلد 3 سے 5 تک" /
    // "3 سے 5 تک جلد") — combinedVolumeBody
    // strips it there, and the dedup strip
    // consuming the same tail keeps تک out of
    // the base. A letter after تک (تکلیف) is
    // content, never the postposition.
    // Round 52 Area C (F1): Roman tak rides
    // the same tail ("jild 3 se 5 tak").
    val takTail =
        "(?:\\s*(?:تک|तक|(?i:tak))(?![a-z\\u0600-\\u06FF\\u0900-\\u097F]))?"
    Regex(
        // Round 39 Area C (F6): جلد نمبر 3/4 extracts
        // like جلد 3/4 (paren stays in the capture).
        "(?i)(?:$BOOK_VOLUME_WORD_PATTERN)" +
            BOOK_VOLUME_WORD_NUMBER_GAP +
            "(\\(?\\s*(?:$body)\\s*\\)?$takTail)"
    ).find(normalized)?.let {
        return it.groupValues.getOrNull(1)?.trim()
    }
    // The trailing volume word must END there — جز
    // inside جزیرہ (island) is no volume word (the
    // generic-جز guard, as in firstVolumesCount), and
    // a Latin word must not continue either (part
    // inside partial). Round 38 Area C (NEW-4): the
    // separator may be a colon or nothing at all
    // (bounded glued: "3/4jild", "(3/4)جلد"), like
    // the word-first colon/glued forms.
    Regex(
        "(?i)(\\(?\\s*(?:$body)\\s*\\)?$takTail)" +
            "[\\s\\-_:]*" +
            "(?:$BOOK_VOLUME_REVERSED_WORD_PATTERN)" +
            "(?![a-z\\u0600-\\u06FF])"
    ).find(normalized)?.groupValues?.getOrNull(1)?.trim()
        ?.let { return it }
    // Round 52-56 Area C (F1) root fix: a BARE
    // word range in a title/query — "Bahar 3 tak
    // 5", "Bahar 3 se le kar 5 tak", "Bahar 3 lay
    // ke 5" — names its volumes with no volume
    // word, exactly as the field form ("3 tak 5")
    // already parsed; the extractor demanded a
    // volume word, so the title read no combined
    // volume and the query read its last number
    // alone. Word separators only: a bare
    // punctuation span ("2020-2024", "Bahar 3-5")
    // still names nothing here, and both
    // endpoints must be bounded volumes, so a
    // year word-span ("2020 to 2024") is no
    // volume range either. A digit must follow
    // the separator (takleef / today guard, as
    // in the field form).
    val bareWordRange = Regex(
        "(?<![\\p{L}\\p{N}.])" +
            "(\\d+)\\s*(?:" +
            BOOK_VOLUME_WORD_RANGE_SEPARATOR_PATTERN +
            ")\\s*(\\d+)(?!\\d)(?!\\.\\d)" +
            takTail
    )
    for (match in bareWordRange.findAll(normalized)) {
        val lo = match.groupValues[1].toIntOrNull()
        val hi = match.groupValues[2].toIntOrNull()
        if (lo != null && hi != null &&
            lo in 1..MAX_BOOK_VOLUME &&
            hi in 1..MAX_BOOK_VOLUME
        ) {
            return match.value.trim()
        }
    }
    return null
}

// Round 35 Area C (F4): the combined phrase inside a
// TITLE ("… جلد 3/4" with no volume field) — same
// numbers, same guard (a volume word must name it).
// Round 36 Area C (C4): optional parentheses around
// the numbers — "فتاویٰ امجدیہ جلد-(3/4)" with a blank
// field read no combined volume at all.
// Round 37 Area C (F5): reversed too ("… 3/4 جلد"),
// via the shared extractor.
internal fun titleCombinedBookVolumeNumbers(
    title: String?
): Set<Int> = combinedBookVolumeNumbers(
    combinedLikePhraseBody(title)
)

// Round 36 Area C (C2): a combined-looking phrase
// beside a volume word inside a title/query, either
// order ("… جلد 3-5/7", "3/4 جلد", "جلد-(3/4)") —
// the title/query twin of isCombinedLikeBookVolume.
internal fun titleHasCombinedLikeBookVolume(
    title: String?
): Boolean = combinedLikePhraseBody(title) != null

// Round 35 Area C (F4): "Jild 3/4" — the original
// combined text behind one label, never "Jild 3".
internal fun combinedBookVolumeLabel(raw: String?): String? {
    val clean = cleanNullTextOrNull(raw)?.trim() ?: return null
    if (combinedBookVolumeNumbers(clean).isEmpty()) return null
    val body = combinedVolumeBody(clean)
    return body.takeIf { it.isNotEmpty() }?.let { "Jild $it" }
}

/** The bounded volume number in [raw] (bare or jild/vol-prefixed,
 * Latin or Urdu digits), or null when absent/out of range. */
internal fun boundedBookVolumeNumber(raw: String?): Int? {
    val clean = cleanNullTextOrNull(raw)?.trim() ?: return null
    // Round 35 Area C (F4): combined/range — no single
    // volume (see combinedBookVolumeNumbers).
    if (combinedBookVolumeNumbers(clean).isNotEmpty()) return null
    // Round 40 Area C (NEW10): an ordinal pair field
    // (حصہ اول و دوم) is combined, never volume 1.
    if (ordinalPairBookVolumeNumbers(clean)
            .isNotEmpty()
    ) return null
    // Round 36 Area C (C2): combined-looking but unsafe
    // (mixed/decimal/comma/out-of-range) — no single
    // volume either; the prefix capture must not take
    // its first number. The all-equal form is the one
    // exception: it names that single volume.
    if (isCombinedLikeBookVolume(clean)) {
        return equalCombinedVolumeNumber(clean)
    }
    val normalized = normalizeVolumeDigits(clean)
    // A JSON numeric volume (2.0) arrives as the text "2.0".
    val decimal = normalized.toDoubleOrNull()
        ?.takeIf { it.isFinite() && it == it.toLong().toDouble() }
        ?.toLong()
    val prefixMatch = BOOK_VOLUME_PREFIX.find(normalized)
    // Round 62-64 Area C (F5/F11) root fix:
    // judge the exponent tail whole (see
    // BOOK_VOLUME_EXPONENT_TAIL_GUARD) —
    // "جلد 2ⓠ0" / "جلد 2ə0" is no volume,
    // never the truncated prefix 2. The
    // prefix pattern itself stays unguarded
    // so normalizeBookVolume still reads
    // the field as numeric-looking and
    // drops it instead of keeping a label.
    if (normalized.toLongOrNull() == null &&
        decimal == null && prefixMatch != null
    ) {
        val captureEnd =
            prefixMatch.groups[2]?.range?.last
        if (captureEnd != null &&
            Regex("^[\\p{L}\\p{M}\\p{S}][+-]?\\d")
                .containsMatchIn(
                    normalized.substring(captureEnd + 1)
                )
        ) return null
    }
    val number = normalized.toLongOrNull() ?: decimal
        ?: prefixMatch?.groupValues?.getOrNull(2)
            ?.let { prefixed ->
                // Round 28 Area C (P3): judge the prefixed
                // decimal whole, like the bare form above —
                // "Jild 2.0" is volume 2, "Jild 2.5" is no
                // volume (never silently Jild 2).
                prefixed.toLongOrNull() ?: prefixed.toDoubleOrNull()
                    ?.takeIf { it.isFinite() && it == it.toLong().toDouble() }
                    ?.toLong()
            }
        // Round 39 Area C (F6): the reversed field
        // forms ("2 جلد" / "2: jild" / "(2)جلد"),
        // judged whole like the prefix form.
        ?: BOOK_VOLUME_REVERSED_FIELD.find(normalized)
            ?.groupValues?.getOrNull(1)
            ?.let { reversed ->
                reversed.toLongOrNull() ?: reversed.toDoubleOrNull()
                    ?.takeIf { it.isFinite() && it == it.toLong().toDouble() }
                    ?.toLong()
            }
        // Round 33 Area C (P4-1): no digits — an ordinal
        // word beside the volume word ("جلد اول") is
        // that volume, exactly as "جلد 1" is.
        ?: ordinalBookVolumeNumber(clean)?.toLong()
        // Round 34 Area C (F3): a BARE ordinal in the
        // volume FIELD ("دوم" / "doum") is that volume
        // too — this function only ever judges the
        // field, where the word is unambiguous, yet it
        // read null and the row sorted unnumbered with
        // the raw label shown. Titles/queries keep the
        // bare-ordinal darja guard (ordinalBookVolume-
        // Number above still needs the volume word).
        ?: bareOrdinalVolumeField(clean)?.toLong()
        ?: return null
    return number.takeIf { it in 1L..MAX_BOOK_VOLUME.toLong() }?.toInt()
}

/** Canonical stored volume: a valid number as its plain digits,
 * a short non-numeric label trimmed, an out-of-range numeric
 * volume dropped (null). */
internal fun normalizeBookVolume(raw: String?): String? {
    val clean = cleanNullTextOrNull(raw)?.trim() ?: return null
    // Round 35 Area C (F4): a combined volume keeps its
    // original text at import/read — canonicalizing it
    // to the first number destroyed the range for good.
    if (combinedBookVolumeNumbers(clean).isNotEmpty()) {
        return clean.takeIf { it.length <= 32 }
    }
    // Round 40 Area C (NEW10): an ordinal pair keeps
    // its original text, like a digit combined form.
    if (ordinalPairBookVolumeNumbers(clean)
            .isNotEmpty()
    ) {
        return clean.takeIf { it.length <= 32 }
    }
    boundedBookVolumeNumber(clean)?.let { return it.toString() }
    // Round 36 Area C (C2): an unsafe combined label
    // keeps its original short text too — "جلد 3/1001"
    // canonicalized to "3" before, destroying it.
    // (The all-equal form already returned its single
    // number above.)
    if (isCombinedLikeBookVolume(clean)) {
        return clean.takeIf { it.length <= 32 }
    }
    // Numeric-looking but out of range (bare or prefixed): drop
    // it rather than display/sort the raw mega/negative value.
    // Round 16 Area C (P3-4): judge the DIGIT-NORMALIZED form —
    // "۹۹۹۹" / "جلد ۹۹۹۹" are numeric too, but \d never matched
    // Urdu digits, so they survived as display labels.
    val normalized = normalizeVolumeDigits(clean)
    val looksNumeric = normalized.toLongOrNull() != null ||
        normalized.matches(Regex("-?\\d+(\\.\\d+)?")) ||
        BOOK_VOLUME_PREFIX.containsMatchIn(normalized) ||
        // Round 39 Area C (F6): an out-of-range
        // reversed field ("9999 جلد" / "(9999) jild")
        // is numeric too — it survived as a display
        // label while its word-first twin dropped.
        BOOK_VOLUME_REVERSED_FIELD.containsMatchIn(normalized)
    if (looksNumeric) return null
    return clean.takeIf { it.length <= 32 }
}

// Fix 304 (code 125, launch crash 5 Dec 2026): the darja index MUST
// be declared here — MIGRATION_7_8 creates it in the database, and
// Room validates the schema after migration (columns + indices).
// The index existed in the DB but not in the entity, so validation
// failed with "Migration didn't properly handle: local_books" and the
// app crashed on first launch after the update. Never create an
// index in a migration without declaring it on the entity.
@Entity(
    tableName = "local_books",
    indices = [Index(value = ["darja"], name = "index_local_books_darja")]
)
data class LocalBookEntity(
    @PrimaryKey val id: String,
    val title: String = "",
    val type: String = "book",
    val source: String = "drive",
    val driveUrl: String = "",
    val downloadUrl: String = "",
    val coverUrl: String = "",
    val bookName: String = "",
    val topic: String = "",
    val darja: String = "",
    val volume: String? = null,
    val year: String? = null,
    val yearUr: String? = null,
    val audience: String? = null,
    val language: String = "ur",
    val sizeBytes: Long = 0L,
    val sizeMB: Double = 0.0,
    // Exact keyword list (JSON array) for the scorer.
    val keywordsJson: String = "[]",
    // Lowercased, space-padded keywords for the whole-word LIKE fetch.
    val keywordsText: String = "",
    val active: Boolean = true,
    // Firestore createdAt, millis since epoch (0 on test data — the
    // on-disk dumps carry no createdAt; the live export fills it).
    // The darja branch orders by this, newest first (Fix 299).
    val createdAtMillis: Long = 0L
) {
    fun toBookEntry(): BookEntry {
        val fileId = id.removePrefix("qb_")
        // Round 13 Area C (P3-1): normalize on READ too. Import
        // normalization (Rounds 3/12) only fixes rows written
        // after it landed — rows already on the phone keep
        // " Notes " / " DawatEIslami " / " UR " until the next
        // data file, and every exact comparison downstream
        // (source link rule, type rank/filter, language chip)
        // missed them. The entry the scorer sees is always
        // canonical, whatever the stored row carries.
        val cleanType = cleanNullText(type).trim().lowercase(Locale.ROOT).ifBlank { "book" }
        val cleanSource = cleanNullText(source).trim().lowercase(Locale.ROOT).ifBlank { "drive" }
        // Round 36 Area C (C5): stored URLs bounded on
        // read too (see boundedStoredUrl).
        val cleanDriveUrl = boundedStoredUrl(driveUrl)
        return BookEntry(
            id = id,
            title = title,
            type = cleanType,
            source = cleanSource,
            driveUrl = cleanDriveUrl,
            // Same rule as BookRepository.scoreEntries (Fix 252/277/282):
            // Dawat-e-Islami books keep their stored direct link; a
            // Drive book's download link is built from the STORED
            // driveUrl's file id (/file/d/ or ?id=), falling back to
            // the doc id only when no file id parses out.
            downloadUrl = if (cleanSource == "dawateislami") {
                boundedStoredUrl(downloadUrl)
            } else {
                val driveFileId = Regex("/file/d/([^/]+)")
                    .find(cleanDriveUrl)?.groupValues?.getOrNull(1)
                    ?: Regex("[?&]id=([^&]+)")
                        .find(cleanDriveUrl)?.groupValues?.getOrNull(1)
                    ?: fileId
                "https://drive.google.com/uc?export=download&id=$driveFileId"
            },
            coverUrl = boundedStoredUrl(coverUrl),
            // Round 31 Area C (P4): trimmed on read too
            // (rows imported before the import trim).
            bookName = cleanNullText(bookName).trim(),
            topic = cleanNullText(topic).trim(),
            // Round 13 Area C (P3-1): darja trimmed — a stored
            // " Sadisa " never equalled the parsed label.
            darja = cleanNullText(darja).trim(),
            volume = normalizeBookVolume(volume),
            year = cleanNullTextOrNull(year)?.trim()
                ?.takeIf { it.isNotEmpty() },
            yearUr = cleanNullTextOrNull(yearUr)?.trim()
                ?.takeIf { it.isNotEmpty() },
            audience = cleanNullTextOrNull(audience)?.trim()
                ?.takeIf { it.isNotEmpty() },
            language = cleanNullText(language).trim().lowercase(Locale.ROOT).ifBlank { "ur" },
            sizeBytes = clampBookSizeBytes(sizeBytes),
            sizeMB = clampBookSizeMB(sizeMB),
            keywords = keywordsFromJson(keywordsJson),
            active = active
        )
    }

    companion object {
        fun fromBookEntry(entry: BookEntry, createdAtMillis: Long = 0L): LocalBookEntity {
            val keywords = normalizeKeywords(entry.keywords)
            return LocalBookEntity(
                id = entry.id,
                title = entry.title,
                // Round 13 Area C (P3-1): canonical on write as
                // well, so a re-stored row never reintroduces
                // the unnormalized form the read side cleans.
                type = entry.type.trim().lowercase(Locale.ROOT).ifBlank { "book" },
                source = entry.source.trim().lowercase(Locale.ROOT).ifBlank { "drive" },
                driveUrl = entry.driveUrl,
                // Stored as-is; toBookEntry() rebuilds the Drive
                // download link from driveUrl, exactly like scoreEntries.
                downloadUrl = entry.downloadUrl,
                coverUrl = entry.coverUrl,
                bookName = entry.bookName,
                topic = entry.topic,
                darja = entry.darja.trim(),
                volume = normalizeBookVolume(entry.volume),
                year = entry.year,
                yearUr = entry.yearUr,
                audience = entry.audience,
                language = entry.language.trim().lowercase(Locale.ROOT).ifBlank { "ur" },
                sizeBytes = clampBookSizeBytes(entry.sizeBytes),
                sizeMB = clampBookSizeMB(entry.sizeMB),
                keywordsJson = keywordsToJson(keywords),
                keywordsText = keywordsToText(keywords),
                active = entry.active,
                createdAtMillis = clampBookCreatedAtMillis(createdAtMillis)
            )
        }
    }
}

// Fix 304 (code 125): same as local_books — the bookName index
// created by MIGRATION_7_8 must be declared here, or Room's
// post-migration validation fails and the app crashes on launch.
@Entity(
    tableName = "local_qa",
    indices = [Index(value = ["bookName"], name = "index_local_qa_bookName")]
)
data class LocalQaEntity(
    @PrimaryKey val id: String,
    val question: String = "",
    val answer: String = "",
    val answerEn: String = "",
    val answerAr: String = "",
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
    val duroodTextAr: String = "",
    val linkedDuroodId: String = "",
    val linkedDuroodLabel: String = "",
    val bookDownloadUrl: String = "",
    val bookPageUrl: String = "",
    val keywordsNormJson: String = "[]",
    val keywordsNormText: String = "",
    val keywordsJson: String = "[]",
    val keywordsText: String = "",
    val active: Boolean = true
) {
    fun toQaEntry(): QaEntry {
        return QaEntry(
            id = id,
            question = question,
            answer = answer,
            answerEn = answerEn,
            answerAr = answerAr,
            questionEn = questionEn,
            questionAr = questionAr,
            questionUr = questionUr,
            referenceEn = cleanNullText(referenceEn),
            referenceAr = cleanNullText(referenceAr),
            title = title,
            titleEn = titleEn,
            titleAr = titleAr,
            bookName = cleanNullText(bookName).trim(),
            reference = cleanNullText(reference),
            // Round 35 Area C (F1): trimmed on read, like
            // bookName — a preserved " Durood " row must
            // meet every compare as "Durood".
            category = cleanNullText(category).trim(),
            duroodTextAr = cleanNullText(duroodTextAr),
            linkedDuroodId = cleanNullText(linkedDuroodId).trim(),
            linkedDuroodLabel = cleanNullText(linkedDuroodLabel),
            bookDownloadUrl = boundedStoredUrl(bookDownloadUrl),
            bookPageUrl = boundedStoredUrl(bookPageUrl),
            // Round 17 Area C (P3): a row imported before the
            // import-side derivation (keywordsNorm absent)
            // still reaches the scorer findable.
            // Round 18 Area C (P3-4): merged + phrase-expanded
            // on read too, so rows already on the phone score
            // on singles and fazilat/title words. (The fetch
            // text refreshes on the next data-file import.)
            // Round 24 Area C (P2): the Arabic title/question
            // join the derivation — they were excluded, so an
            // Arabic question (ما حكم الصلاة) never fetched or
            // scored the stored Arabic answer offline. On read
            // this also rescues rows already on the phone once
            // fetched by any other token; their fetch TEXT
            // gains the Arabic words on the next data-file
            // import refresh.
            keywordsNorm = mergeKeywordsNorm(
                keywordsFromJson(
                    keywordsNormJson, MAX_KEYWORDS_NORM
                ),
                keywordsFromJson(keywordsJson),
                // A Durood row's answer IS its fazilat text —
                // its words (khwab / shifa / rizq) must be
                // searchable. Ordinary Q&A answers stay out:
                // their words would flood the fetch.
                listOf(
                    title, question, titleEn, questionEn,
                    questionUr, titleAr, questionAr
                // Round 35 Area C (F1): trimmed compare —
                // a padded row's answer words never
                // derived into keywordsNorm.
                ) + if (category.trim().equals("Durood", ignoreCase = true)) {
                    listOf(answer)
                } else {
                    emptyList()
                }
            ),
            keywords = keywordsFromJson(keywordsJson),
            active = active
        )
    }

    companion object {
        fun fromQaEntry(entry: QaEntry): LocalQaEntity {
            val keywords = normalizeKeywords(entry.keywords)
            // Round 18 Area C (P3-4): merged derivation (see
            // mergeKeywordsNorm) — stored phrases expand to
            // singles and title/question words always join.
            val keywordsNorm = mergeKeywordsNorm(
                entry.keywordsNorm,
                keywords,
                listOf(
                    entry.title, entry.question,
                    entry.titleEn, entry.questionEn,
                    entry.questionUr, entry.titleAr,
                    entry.questionAr
                ) + if (entry.category.trim().equals(
                        "Durood", ignoreCase = true
                    )
                ) {
                    listOf(entry.answer)
                } else {
                    emptyList()
                }
            )
            return LocalQaEntity(
                id = entry.id,
                question = entry.question,
                answer = entry.answer,
                answerEn = entry.answerEn,
                answerAr = entry.answerAr,
                questionEn = entry.questionEn,
                questionAr = entry.questionAr,
                questionUr = entry.questionUr,
                referenceEn = entry.referenceEn,
                referenceAr = entry.referenceAr,
                title = entry.title,
                titleEn = entry.titleEn,
                titleAr = entry.titleAr,
                bookName = entry.bookName,
                reference = entry.reference,
                // Round 35 Area C (F1): canonical on write
                // too — preserve never re-stores padding.
                category = entry.category.trim(),
                duroodTextAr = entry.duroodTextAr,
                linkedDuroodId = entry.linkedDuroodId,
                linkedDuroodLabel = entry.linkedDuroodLabel,
                bookDownloadUrl = entry.bookDownloadUrl,
                bookPageUrl = entry.bookPageUrl,
                keywordsNormJson = keywordsToJson(
                    keywordsNorm, MAX_KEYWORDS_NORM
                ),
                keywordsNormText = keywordsToText(
                    keywordsNorm, MAX_KEYWORDS_NORM
                ),
                keywordsJson = keywordsToJson(keywords),
                keywordsText = keywordsToText(keywords),
                active = entry.active
            )
        }
    }
}

// One row per data file ("starter" | "books"): which manifest
// version is on the phone, when it landed, how many entries it
// holds. The sync manager reads this — never the tables — to decide
// whether a download is due, and the repositories read it to know
// whether a search can run yet.
@Entity(tableName = "local_data_meta")
data class LocalDataMetaEntity(
    @PrimaryKey val key: String,
    val version: Int = 0,
    val updatedAtMillis: Long = 0L,
    val entryCount: Int = 0
)
