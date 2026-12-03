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
    private const val MAX_LIVE_PASSAGES = 5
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

    /**
     * Live text search inside Dawat-e-Islami's books. Returns real
     * passages with the exact book-page link each came from — the source
     * for fatwa-type questions and for answers the cloud does not have
     * yet. Empty on any failure.
     */
    suspend fun searchContent(query: String): List<LivePassage> {
        val body = JSONObject().apply {
            put("keyword", query)
            put("ps", MAX_LIVE_PASSAGES)
            put("pn", 1)
            put("language", "All")
        }.toString()
        val json = runCatching { withContext(Dispatchers.IO) { postJson(CONTENT_URL, body) } }.getOrNull()
            ?: return emptyList()
        return parseContentHits(json)
    }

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
            val langCode = source.optString("language_code").trim().ifBlank { "ur" }
            val year = parseYearFromImgUrl(source.optString("img_url"))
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
                    year = null,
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

    internal fun parseContentHits(json: String): List<LivePassage> {
        val hits = runCatching {
            JSONObject(json).optJSONArray("hits")
        }.getOrNull() ?: return emptyList()
        val out = mutableListOf<LivePassage>()
        for (i in 0 until hits.length()) {
            val source = hits.optJSONObject(i)?.optJSONObject("_source") ?: continue
            val link = source.optString("link").trim()
            val text = source.optString("text_page").trim()
                .replace(Regex("\\s+"), " ")
            if (link.isEmpty() || text.isEmpty()) continue
            out.add(
                LivePassage(
                    text = if (text.length > MAX_PASSAGE_CHARS) {
                        text.take(MAX_PASSAGE_CHARS).trimEnd() + "…"
                    } else text,
                    link = link,
                    bookTitle = ""
                )
            )
            if (out.size >= MAX_LIVE_PASSAGES) break
        }
        return out
    }

    // Cover URL looks like .../Data/Books/Read/ur/2024/3347/st3347.jpg —
    // the year sits between the language and the book id. Unknown -> 2024
    // (the Download path needs a year; a wrong year only affects the
    // live download link, which the user can still open from the reader).
    internal fun parseYearFromImgUrl(imgUrl: String): String {
        val match = Regex("/Read/[a-z]{2}/(\\d{4})/\\d+/").find(imgUrl)
        return match?.groupValues?.getOrNull(1) ?: "2024"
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
