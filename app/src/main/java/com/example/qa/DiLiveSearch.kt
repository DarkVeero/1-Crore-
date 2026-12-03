package com.example.qa

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

// Fix 270 (Live DI search, 3 Dec 2026): the second layer of the Ask/Book
// system — Drive first, Dawat-e-Islami's own live search second.
//
// Owner order (3 Dec 10:44–11:15 PKT): "search wahan se ho" — when the
// Drive index (qa_books / qa_knowledge) has no match, the app asks
// Dawat-e-Islami's own global search (search.dawateislami.net) LIVE, per
// the user's own words, and brings back real books + real passages with
// real links, in order. Nothing has to be pre-added to our cloud: the AI
// goes and finds it for each input. The AI is trained (qa_config) to
// review 2–3 times before answering — and the app enforces it: ONLY
// results that come back from the live API are ever shown. A title or
// link the live search did not return is never displayed, so a wrong or
// invented link can never reach the user.
//
// The API is DI's own search backend (found by reading their search
// site's JS, verified live 3 Dec 10:45 PKT):
//   POST https://www.dawateislami.net/searchapi/global/book
//     {"keyword": "...", "ps": 10, "pn": 1, "language": "All"}
//     -> Elasticsearch JSON: hits[]. _source has title, native_name
//        (Urdu), roman_name, language, language_code, img_url (cover,
//        .../Read/{lang}/{year}/{bookId}/st{bookId}.jpg), book_coma
//        (book id), roman_url (reader slug), category_name.
//   POST https://www.dawateislami.net/searchapi/global/search-content
//     same body -> hits[]. _source has link (exact book page URL),
//        text_page (the passage), img_url, book_in_lang_id.
//     -> used for live passages (including fatwa text) in Question mode.
// GET on either endpoint is 404 — POST only. No key, no sign-in.
// The download link is built from the hit the same way the 5 seeded DI
// books were verified (2 Dec): Download/{lang}/pdf/{year}/{id}-1.pdf.

data class LivePassage(
    val text: String = "",
    val link: String = "",
    val bookTitle: String = ""
)

object DiLiveSearch {

    private const val SEARCH_BASE = "https://www.dawateislami.net/searchapi/global"
    private const val BOOKS_URL = "$SEARCH_BASE/book"
    private const val CONTENT_URL = "$SEARCH_BASE/search-content"
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000
    private const val SIZE_TIMEOUT_MS = 6_000L
    private const val MAX_LIVE_BOOKS = 10
    // Fix 274: at most 3 live passages (best-matching first) from 20
    // candidates — the gate drops the junk, the score orders the rest.
    private const val MAX_LIVE_PASSAGES = 3
    private const val CONTENT_PAGE_SIZE = 20
    private const val MAX_PASSAGE_CHARS = 600

    /**
     * Live book search on Dawat-e-Islami's library. Returns real books
     * only — title, Urdu name, cover, language and a direct download
     * link built from the hit. Empty on any failure (no network, bad
     * reply, no hits): the caller then shows "Not available yet".
     */
    suspend fun searchBooks(query: String): List<BookEntry> {
        val body = JSONObject().apply {
            put("keyword", query)
            put("ps", MAX_LIVE_BOOKS)
            put("pn", 1)
            put("language", "All")
        }.toString()
        val json = runCatching { withContext(Dispatchers.IO) { postJson(BOOKS_URL, body) } }.getOrNull()
            ?: return emptyList()
        val entries = parseBookHits(json)
        if (entries.isEmpty()) return emptyList()
        // Best-effort sizes: a HEAD on each download link, in parallel,
        // capped as a whole — a slow or missing size never blocks the
        // results (size stays 0 and the card simply shows no size).
        val sized = runCatching {
            withTimeoutOrNull(SIZE_TIMEOUT_MS) {
                entries.map { entry ->
                    async(Dispatchers.IO) { entry to headSizeBytes(entry.downloadUrl) }
                }.awaitAll().map { (entry, bytes) ->
                    if (bytes > 0) entry.copy(
                        sizeBytes = bytes,
                        sizeMB = bytes / (1024.0 * 1024.0)
                    ) else entry
                }
            }
        }.getOrNull() ?: entries
        return sized
    }

    // Fix 274 (owner 3 Dec 12:09 PKT — screenshot: sawal Durood ka,
    // jawab khane ka aa raha tha, plus "html" / "null" passages): the
    // live content search now has a RELEVANCE GATE. The DI API matches
    // loosely — it returned a food passage for a Durood question and
    // literal "html" / "null" texts — so the app no longer shows what
    // the API returns raw. Only a passage that shares the question's
    // TOPIC (its real content words, spelling variants + Urdu script
    // included) is ever shown, best-matching first. A wrong answer is
    // worse than no answer: when nothing passes the gate, the caller
    // shows "Not available yet" instead of a wrong passage.
    suspend fun searchContent(query: String): List<LivePassage> {
        // The question's topic words only ("dorood kab prhna chahye
        // kab nhe" -> "dorood prhna") — the filler words (kab, chahye,
        // nhe, kya, hai...) are what made the API match food, timings
        // and everything else. No topic words at all -> no safe live
        // answer, return empty rather than guessing.
        val topicTokens = extractTopicTokens(query)
        if (topicTokens.isEmpty()) return emptyList()
        val body = JSONObject().apply {
            put("keyword", topicTokens.joinToString(" "))
            put("ps", CONTENT_PAGE_SIZE)
            put("pn", 1)
            put("language", "All")
        }.toString()
        val json = runCatching { withContext(Dispatchers.IO) { postJson(CONTENT_URL, body) } }.getOrNull()
            ?: return emptyList()
        return parseContentHits(json, topicTokens)
    }

    // Fix 274: the question's real content words — tokenized on Unicode
    // letters (Roman Urdu, Urdu script, English all work), filler words
    // dropped. "dorood kab prhna chahye kab nhe" -> ["dorood",
    // "prhna"]; "درود کب پڑھنا چاہیے" -> ["درود", "پڑھنا"]. An empty
    // result means the question has no topic to match on — the caller
    // then shows no live passages at all.
    // Fix 276 (B-NEW-13): 2-letter non-Latin tokens are kept — Urdu
    // "حج" (Hajj) is only 2 chars, and dropping it left a pure-Urdu
    // Hajj question with no live passages at all. 2-letter Latin
    // tokens stay dropped (they are filler: "is", "to", "do").
    internal fun extractTopicTokens(question: String): List<String> {
        return question.lowercase()
            .split(Regex("[^\\p{L}]+"))
            .filter { (it.length >= 3 || it.any { ch -> ch !in 'a'..'z' }) && it !in STOPWORDS }
            .distinct()
    }

    // Fix 274: spelling variants + the Urdu-script form for the words
    // users ask about most — a Roman question must still match Urdu
    // book text (درود in the passage for a "dorood" question), and an
    // Urdu question must match the same passage. A token not listed
    // here matches itself only.
    internal val TOPIC_VARIANTS: Map<String, List<String>> = mapOf(
        "dorood" to listOf("dorood", "drood", "darood", "durud", "درود"),
        "drood" to listOf("dorood", "drood", "darood", "durud", "درود"),
        "darood" to listOf("dorood", "drood", "darood", "durud", "درود"),
        "durud" to listOf("dorood", "drood", "darood", "durud", "درود"),
        "درود" to listOf("dorood", "drood", "darood", "durud", "درود"),
        "prhna" to listOf("prhna", "parhna", "padhna", "پڑھنا", "پڑھنے"),
        "parhna" to listOf("prhna", "parhna", "padhna", "پڑھنا", "پڑھنے"),
        "padhna" to listOf("prhna", "parhna", "padhna", "پڑھنا", "پڑھنے"),
        "پڑھنا" to listOf("prhna", "parhna", "padhna", "پڑھنا", "پڑھنے"),
        "namaz" to listOf("namaz", "namaaz", "نماز"),
        "namaaz" to listOf("namaz", "namaaz", "نماز"),
        "نماز" to listOf("namaz", "namaaz", "نماز"),
        "roza" to listOf("roza", "روزہ", "روزے"),
        "روزہ" to listOf("roza", "روزہ", "روزے"),
        "wudu" to listOf("wudu", "wuzu", "وضو"),
        "wuzu" to listOf("wudu", "wuzu", "وضو"),
        "وضو" to listOf("wudu", "wuzu", "وضو"),
        "quran" to listOf("quran", "قرآن"),
        "قرآن" to listOf("quran", "قرآن"),
        "hajj" to listOf("hajj", "حج"),
        "حج" to listOf("hajj", "حج"),
        "zakat" to listOf("zakat", "زکوٰۃ", "زکوۃ"),
        "زکوٰۃ" to listOf("zakat", "زکوٰۃ", "زکوۃ"),
        "nikah" to listOf("nikah", "نکاح"),
        "نکاح" to listOf("nikah", "نکاح"),
        "janaza" to listOf("janaza", "جنازہ"),
        "جنازہ" to listOf("janaza", "جنازہ"),
        "fatwa" to listOf("fatwa", "فتوی", "فتاوی"),
        "فتوی" to listOf("fatwa", "فتوی", "فتاوی"),
        "sunnat" to listOf("sunnat", "سنت"),
        "سنت" to listOf("sunnat", "سنت"),
        "farz" to listOf("farz", "فرض"),
        "فرض" to listOf("farz", "فرض"),
        "jaiz" to listOf("jaiz", "jayez", "جائز"),
        "jayez" to listOf("jaiz", "jayez", "جائز"),
        "جائز" to listOf("jaiz", "jayez", "جائز"),
        "sawab" to listOf("sawab", "ثواب"),
        "ثواب" to listOf("sawab", "ثواب"),
        "fazilat" to listOf("fazilat", "فضیلت"),
        "فضیلت" to listOf("fazilat", "فضیلت"),
        "gunah" to listOf("gunah", "گناہ"),
        "گناہ" to listOf("gunah", "گناہ"),
        "dua" to listOf("dua", "دعا"),
        "دعا" to listOf("dua", "دعا"),
        "jumma" to listOf("jumma", "juma", "جمعہ"),
        "juma" to listOf("jumma", "juma", "جمعہ"),
        "جمعہ" to listOf("jumma", "juma", "جمعہ"),
        "tareeqa" to listOf("tareeqa", "tarika", "طریقہ"),
        "tarika" to listOf("tareeqa", "tarika", "طریقہ"),
        "طریقہ" to listOf("tareeqa", "tarika", "طریقہ"),
        // Fix 276 (B-NEW-12): the English/Roman forms users actually
        // type — a "salah" question must match a passage that only
        // contains نماز, "fasting" one that only contains روزہ, and so
        // on. Without these rows those live matches scored 0 and the
        // user got "Not available yet" for a question the books answer.
        "salah" to listOf("salah", "namaz", "namaaz", "نماز"),
        "prayer" to listOf("prayer", "salah", "namaz", "namaaz", "نماز"),
        "fasting" to listOf("fasting", "roza", "روزہ", "روزے"),
        "ablution" to listOf("ablution", "wudu", "wuzu", "وضو"),
        "wudhu" to listOf("wudu", "wuzu", "وضو"),
        "zakaat" to listOf("zakat", "زکوٰۃ", "زکوۃ"),
        "quraan" to listOf("quran", "قرآن")
    )

    // Fix 274: filler words that carry no topic — dropping them is what
    // stops the API matching on "kab" / "chahye" / "kya" and returning
    // food, timings and everything else for a Durood question.
    internal val STOPWORDS: Set<String> = setOf(
        "kab", "chahye", "chahiye", "chahte", "chahta", "nhe", "nhi",
        "nahi", "nahin", "kya", "kia", "hai", "he", "hain", "ka", "ki",
        "ko", "ke", "se", "mein", "me", "main", "par", "aur", "ya",
        "to", "tu", "tum", "mera", "meri", "mere", "apna", "apni",
        "ye", "yeh", "wo", "woh", "kabhi", "kese", "kaise", "kahan",
        "kidhar", "kyun", "kyon", "batao", "bataen", "bataein", "dein",
        "do", "mujhe", "humein", "hamen", "karna", "karne", "hota",
        "hoti", "hote", "jata", "jati", "jate", "milta", "milti",
        "milte", "jata", "wala", "wali", "wale", "kis", "kiss", "kon",
        "kaun", "kyun", "kyu", "the", "a", "an", "is", "are", "was",
        "were", "when", "what", "how", "why", "where", "which",
        "should", "can", "could", "would", "do", "does", "did",
        "please", "tell", "give", "gives", "of", "in", "on", "for",
        "and", "or", "not", "no", "to", "i", "you", "we", "it", "its",
        "کب", "چاہیے", "چاہئے", "نہیں", "نہ", "کیا", "ہے", "ہیں",
        "کا", "کی", "کو", "کے", "سے", "میں", "پر", "اور", "یا",
        "تو", "یہ", "وہ", "مجھے", "ہمیں", "بتائیں", "دیں", "دو",
        "کرنا", "کرنے", "ہوتا", "ہوتی", "کیسے", "کہاں", "کیوں",
        "کبھی", "والا", "والی", "والے", "کس", "کون"
    )

    private fun postJson(url: String, body: String): String? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Referer", "https://search.dawateislami.net/")
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            doOutput = true
        }
        try {
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            return connection.inputStream.bufferedReader().readText()
        } catch (e: Exception) {
            return null
        } finally {
            connection.disconnect()
        }
    }

    private fun headSizeBytes(url: String): Long {
        if (url.isBlank()) return 0L
        val connection = runCatching {
            (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = 4_000
                readTimeout = 4_000
            }
        }.getOrNull() ?: return 0L
        try {
            if (connection.responseCode !in 200..399) return 0L
            return connection.getHeaderFieldLong("Content-Length", 0L)
        } catch (e: Exception) {
            return 0L
        } finally {
            connection.disconnect()
        }
    }

    // Fix 276 (B-NEW-1): a hit whose year or language cannot be read
    // is SKIPPED, never given a fabricated link. Before this, a hit
    // without img_url got "Download/ur/pdf/2024/<id>-1.pdf" — a guessed
    // year + defaulted language that 404s when tapped.
    internal fun parseBookHits(json: String): List<BookEntry> {
        val hits = runCatching {
            JSONObject(json).optJSONArray("hits")
        }.getOrNull() ?: return emptyList()
        val out = mutableListOf<BookEntry>()
        for (i in 0 until hits.length()) {
            val source = hits.optJSONObject(i)?.optJSONObject("_source") ?: continue
            val title = source.optString("title").trim()
            val bookId = source.optInt("book_coma", 0)
            if (title.isEmpty() || bookId <= 0) continue
            val langCode = source.optString("language_code").trim()
            if (langCode.isEmpty()) continue
            val year = parseYearFromImgUrl(source.optString("img_url")) ?: continue
            val slug = source.optString("roman_url").trim()
            val downloadUrl = buildString {
                append("https://data2.dawateislami.net/Data/Books/Download/")
                append(langCode).append("/pdf/")
                append(year).append("/").append(bookId).append("-1.pdf")
                if (slug.isNotEmpty()) append("?fn=").append(URLEncoder.encode(slug, "UTF-8"))
            }
            out.add(
                BookEntry(
                    id = "di_live_$bookId",
                    title = title,
                    type = "book",
                    source = "dawateislami",
                    driveUrl = "",
                    downloadUrl = downloadUrl,
                    coverUrl = source.optString("img_url").trim(),
                    bookName = source.optString("native_name").trim().ifBlank { title },
                    volume = parseVolumeFromTitle(title),
                    // Fix 277 (B-NEW-17): live books carry the year
                    // parsed from the cover URL, so the card can show
                    // it (it was null before — live books never showed
                    // a year). It is the publication year, e.g. "2024".
                    year = year,
                    yearUr = null,
                    audience = null,
                    language = langCode,
                    sizeBytes = 0L,
                    sizeMB = 0.0,
                    keywords = emptyList(),
                    active = true
                )
            )
            if (out.size >= MAX_LIVE_BOOKS) break
        }
        return out
    }

    // Fix 276 (R10-P1-1 + B-NEW-2): the gate now works on the SHOWN
    // excerpt, not the whole page. The DI API returns whole book PAGES
    // (up to ~10k chars); Fix 274 scored the full page but displayed
    // only its first 600 chars — so the top passages scored 6/5/5 yet
    // showed ZERO Durood words, and the food passage still passed on
    // mentions past the shown head. Now: find the first topic-word
    // occurrence (harakat-stripped, so vocalized "دُرُود" matches
    // "درود"), cut a ≤600-char window around it, then gate + score
    // THAT excerpt. The shown text always contains the topic. A
    // passage with no topic word anywhere is dropped outright. And the
    // gate now demands the most-specific (first) topic token plus a
    // score of at least 2 when the question has 2+ topic words — a
    // Quran-reading passage that merely shares "prhna" no longer
    // passes. Empty result means "Not available yet" — never a wrong
    // passage.
    internal fun parseContentHits(json: String, topicTokens: List<String>): List<LivePassage> {
        val hits = runCatching {
            JSONObject(json).optJSONArray("hits")
        }.getOrNull() ?: return emptyList()
        val scored = mutableListOf<Pair<LivePassage, Int>>()
        for (i in 0 until hits.length()) {
            val source = hits.optJSONObject(i)?.optJSONObject("_source") ?: continue
            val link = source.optString("link").trim()
            val text = source.optString("text_page").trim()
                .replace(Regex("\\s+"), " ")
            if (!isUsablePassage(text, link)) continue
            val (stripped, indexMap) = stripHarakatMapped(text)
            val matchIdx = firstTopicIndex(stripped.lowercase(), topicTokens)
            if (matchIdx < 0) continue
            val excerpt = windowAround(text, indexMap[matchIdx])
            val score = passageScore(excerpt, topicTokens)
            if (!passesGate(score, topicTokens, excerpt)) continue
            // Fix 277 (B-NEW-16): the passage now carries its book's
            // title (title, else the Urdu native_name) — it was always
            // "" before, so the card showed text with no book name.
            val bookTitle = source.optString("title").trim()
                .ifBlank { source.optString("native_name").trim() }
            scored.add(LivePassage(text = excerpt, link = link, bookTitle = bookTitle) to score)
        }
        return scored.sortedByDescending { it.second }
            .take(MAX_LIVE_PASSAGES)
            .map { it.first }
    }

    // Fix 276 (B-NEW-2): the gate. The first topic token is the most
    // specific — usually the subject itself (e.g. "dorood") — so a
    // passage that never mentions it is about something else, however
    // many other words it shares. With 2+ topic words, one shared word
    // is not enough. A single-token question needs only that token.
    internal fun passesGate(score: Int, topicTokens: List<String>, excerpt: String): Boolean {
        if (topicTokens.isEmpty() || score <= 0) return false
        if (!tokenMatches(excerpt, topicTokens.first())) return false
        if (topicTokens.size >= 2 && score < 2) return false
        return true
    }

    // Fix 276: does this one token (any spelling variant, harakat
    // ignored) occur in the text at all?
    internal fun tokenMatches(text: String, token: String): Boolean {
        return tokenBestCount(stripHarakat(text).lowercase(), token) > 0
    }

    // Fix 276: earliest occurrence of any topic variant in the text,
    // or -1. Used to centre the shown window on the topic.
    internal fun firstTopicIndex(strippedLowerText: String, topicTokens: List<String>): Int {
        var best = -1
        for (token in topicTokens) {
            val variants = TOPIC_VARIANTS[token] ?: listOf(token)
            for (v in variants) {
                val idx = strippedLowerText.indexOf(stripHarakat(v).lowercase())
                if (idx >= 0 && (best < 0 || idx < best)) best = idx
            }
        }
        return best
    }

    // Fix 276: a ≤600-char window around the topic-word occurrence, cut
    // at word boundaries, with "…" where text was cut off. The match
    // always sits inside the window, so the shown excerpt always
    // contains the topic.
    internal fun windowAround(text: String, matchIndex: Int): String {
        val start = maxOf(0, matchIndex - 200)
        val startAtWord = if (start == 0) 0 else {
            val nextSpace = text.indexOf(' ', start)
            if (nextSpace < 0 || nextSpace > matchIndex) start else nextSpace + 1
        }
        val end = minOf(text.length, startAtWord + MAX_PASSAGE_CHARS)
        val endAtWord = if (end == text.length) end else {
            val prevSpace = text.lastIndexOf(' ', end)
            if (prevSpace <= startAtWord) end else prevSpace
        }
        val core = text.substring(startAtWord, endAtWord).trim()
        return buildString {
            if (startAtWord > 0) append("…")
            append(core)
            if (endAtWord < text.length) append("…")
        }
    }

    // Fix 276: Arabic harakat (U+064B–U+0652), superscript alef
    // (U+0670) and tatweel (U+0640) are stripped for MATCHING only —
    // the displayed text keeps its airaab. Vocalized "دُرُود" must
    // match unvocalized "درود", or matches only come from unvocalized
    // mentions deep in the page.
    internal fun stripHarakat(text: String): String {
        return text.filter { ch ->
            ch !in '\u064B'..'\u0652' && ch != '\u0670' && ch != '\u0640'
        }
    }

    // Fix 276: like stripHarakat, but also returns for each kept char
    // its index in the original text, so a match found in the stripped
    // text maps back to the exact spot in the displayed text.
    internal fun stripHarakatMapped(text: String): Pair<String, IntArray> {
        val kept = StringBuilder()
        val map = ArrayList<Int>()
        for (i in text.indices) {
            val ch = text[i]
            if (ch in '\u064B'..'\u0652' || ch == '\u0670' || ch == '\u0640') continue
            kept.append(ch)
            map.add(i)
        }
        return kept.toString() to map.toIntArray()
    }

    // Fix 274: junk filter — the API returns literal "html" / "null"
    // texts for some hits, and links that are not book pages. A real
    // passage is at least a sentence of book text with a bookslibrary
    // page link.
    // Fix 277 (B-NEW-15): the link check no longer hard-codes one
    // prefix — http/https, with/without www, and any dawateislami.net
    // host all pass, as long as the path is a bookslibrary page. A DI
    // link-format change no longer kills every live passage at once.
    internal fun isUsablePassage(text: String, link: String): Boolean {
        if (!isBookslibraryLink(link)) return false
        val t = text.trim()
        if (t.length < 60) return false
        if (t.lowercase() in setOf("html", "null", "...", "..", "…")) return false
        return true
    }

    // Fix 277 (B-NEW-15): normalise before the check — scheme and www
    // are ignored, host must be dawateislami.net, path must be a
    // bookslibrary page. Anything unparseable fails closed.
    internal fun isBookslibraryLink(link: String): Boolean {
        val trimmed = link.trim()
        if (trimmed.isEmpty()) return false
        return runCatching {
            val uri = java.net.URI(trimmed)
            val host = uri.host?.lowercase()?.removePrefix("www.") ?: return@runCatching false
            val path = uri.path ?: ""
            host == "dawateislami.net" && path.startsWith("/bookslibrary/")
        }.getOrDefault(false)
    }

    // Fix 274: how much of the question's topic a passage carries —
    // each topic token counts its best-matching variant's occurrences
    // (capped at 3 per token so one repeated word cannot dominate).
    // A passage about food scores 0 for a Durood question.
    // Fix 276: scored on the SHOWN excerpt (the window), with harakat
    // stripped — vocalized "دُرُود" counts the same as "درود".
    internal fun passageScore(text: String, topicTokens: List<String>): Int {
        val strippedLower = stripHarakat(text).lowercase()
        var score = 0
        for (token in topicTokens) {
            score += tokenBestCount(strippedLower, token)
        }
        return score
    }

    // Fix 276: one token's best-matching variant occurrence count
    // (capped at 3), on already-stripped lowercased text.
    internal fun tokenBestCount(strippedLowerText: String, token: String): Int {
        val variants = TOPIC_VARIANTS[token] ?: listOf(token)
        var best = 0
        for (v in variants) {
            val needle = stripHarakat(v).lowercase()
            if (needle.isEmpty()) continue
            var count = 0
            var idx = strippedLowerText.indexOf(needle)
            while (idx >= 0 && count < 3) {
                count++
                idx = strippedLowerText.indexOf(needle, idx + needle.length)
            }
            if (count > best) best = count
        }
        return best
    }

    // Cover URL looks like .../Data/Books/Read/ur/2024/3347/st3347.jpg —
    // the year sits between the language and the book id.
    // Fix 276 (B-NEW-1): returns null when the year cannot be parsed —
    // the caller skips the hit instead of inventing a "2024" link.
    internal fun parseYearFromImgUrl(imgUrl: String): String? {
        val match = Regex("/Read/[a-z]{2}/(\\d{4})/\\d+/").find(imgUrl)
        return match?.groupValues?.getOrNull(1)
    }

    // "Bahar-e-Shariat jild-1" -> "1"; "جلد ۳" -> "3". Latin + Urdu digits.
    internal fun parseVolumeFromTitle(title: String): String? {
        val normalized = title.map { ch ->
            when (ch) {
                in '۰'..'۹' -> ('0' + (ch - '۰'))
                in '٠'..'٩' -> ('0' + (ch - '٠'))
                else -> ch
            }
        }.joinToString("")
        val match = Regex("(?i)(jild|جلد|vol\\.?|volume)\\s*-?\\s*(\\d+)").find(normalized)
        return match?.groupValues?.getOrNull(2)
    }
}
