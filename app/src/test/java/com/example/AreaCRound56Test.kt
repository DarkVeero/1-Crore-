package com.example

import android.content.Context
import androidx.compose.ui.text.LinkAnnotation
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementParser
import com.example.announcements.OrderedIdListStore
import com.example.announcements.fcmRetractKind
import com.example.announcements.fcmSyncRequested
import com.example.announcements.isValidHttpUrlWithHost
import com.example.data.local.AppDatabase
import com.example.data.local.LocalBookEntity
import com.example.data.local.boundedBookVolumeNumber
import com.example.data.local.buildAudienceDarjaQuery
import com.example.data.local.combinedBookVolumeNumbers
import com.example.data.local.normalizeBookVolume
import com.example.data.local.ordinalPairBookVolumeNumbers
import com.example.data.local.titleCombinedBookVolumeNumbers
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.GeminiBookSuggest
import com.example.qa.LocalDataSync
import com.example.qa.canonicalBookType
import com.example.qa.canonicalConfigLanguage
import com.example.qa.parseQaConfigData
import com.example.ui.components.buildLinkifiedAnnouncementBody
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 56 Area C regression tests (written, not
// run here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound56Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val now = System.currentTimeMillis()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(
            context, AppDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun books() = BookRepository(context, db)

    private fun linkUrls(body: String): List<String> {
        val linkified = buildLinkifiedAnnouncementBody(body)
        return linkified.getLinkAnnotations(0, linkified.length)
            .map { (it.item as LinkAnnotation.Url).url }
    }

    // F1: lay ke / se lay ke / le-kar / le-ke /
    // lay-kr / se-lay-kr / laykr / سے لےکے —
    // digit ranges + dedup (ordinal too).
    @Test
    fun volumeLayKeSpellings() {
        for (raw in listOf(
            "jild 3 lay ke 5 tak",
            "jild 3 se lay ke 5 tak",
            "jild 3 le-kar 5 tak",
            "jild 3 le-ke 5 tak",
            "jild 3 lay-kr 5 tak",
            "jild 3 se-lay-kr 5 tak",
            "jild 3 laykr 5 tak",
            "جلد 3 سے لےکے 5 تک",
            "3 lay ke 5"
        )) {
            assertEquals(
                raw, setOf(3, 4, 5),
                combinedBookVolumeNumbers(raw)
            )
            assertNull(raw, boundedBookVolumeNumber(raw))
            assertEquals(
                raw, raw, normalizeBookVolume(raw)
            )
            assertEquals(
                raw, setOf(3, 4, 5),
                titleCombinedBookVolumeNumbers(
                    "Bahar $raw"
                )
            )
            assertEquals(
                raw, setOf(3, 4, 5),
                books().volumeNumbers(
                    BookEntry(title = "Bahar $raw")
                )
            )
            assertNull(raw, books().requestedVolume(raw))
            // Dedup twin meets the hyphen form.
            assertEquals(
                raw,
                books().bookDedupKey(
                    BookEntry(title = "Bahar jild 3-5")
                ),
                books().bookDedupKey(
                    BookEntry(title = "Bahar $raw")
                )
            )
        }
        for (raw in listOf(
            "hissa awwal lay ke soum tak",
            "awwal lay ke soum tak hissa",
            "hissa awwal se lay ke soum tak",
            "hissa awwal le-kar soum tak",
            "hissa awwal laykr soum tak",
            "awwal laykr soum tak hissa",
            "حصہ اول سے لےکے سوم تک",
            "اول سے لےکے سوم تک حصہ"
        )) {
            assertEquals(
                raw, setOf(1, 2, 3),
                ordinalPairBookVolumeNumbers(raw)
            )
        }
        assertEquals(
            books().bookDedupKey(
                BookEntry(
                    title = "Bahar part first-third"
                )
            ),
            books().bookDedupKey(
                BookEntry(
                    title = "Bahar hissa awwal " +
                        "lay ke soum tak"
                )
            )
        )
        // Guard: no digit after the phrase.
        assertEquals(
            3,
            books().requestedVolume(
                "jild 3 lay ke aaya"
            )
        )
    }

    // F2: [:now] / [\now] / [now,:now] /
    // [/*x*/;now] malformed — rank 0, parity
    // with the real parse.
    @Test
    fun arrayStampDelimiterMalformed() {
        fun arrayStamp(raw: String): Long? =
            OrderedIdListStore
                .boundedJsonFieldStampMax(
                    raw, setOf("timestamps"),
                    fieldDepth = 1,
                    maxScanChars = raw.length,
                    arrayStampFields =
                        setOf("timestamps")
                )["timestamps"]
        for (raw in listOf(
            "{\"timestamps\":[:$now]}",
            "{\"timestamps\":[\\$now]}",
            "{\"timestamps\":[$now,:$now]}",
            "{\"timestamps\":[/*x*/;$now]}",
            "{\"timestamps\":[/*x*/:$now]}"
        )) {
            assertEquals(raw, 0L, arrayStamp(raw))
        }
        // Legit twins stay fresh: comment
        // before a real element, ';' between
        // elements, comment before ';'.
        assertEquals(
            now,
            arrayStamp(
                "{\"timestamps\":[/*x*/$now]}"
            )
        )
        assertEquals(
            now,
            arrayStamp(
                "{\"timestamps\":[$now /*x*/ ; $now]}"
            )
        )
        assertEquals(
            now,
            arrayStamp("{\"timestamps\":[$now;$now]}")
        )
    }

    // F3: spaced minus family signs like '-':
    // no volume. Dots 066B/22C5/2219/2E33 too.
    @Test
    fun volumeSpacedMinusAndDots() {
        for (mark in listOf(
            "\u2010", "\u2011", "\u2012", "\u2014",
            "\u2015", "\uFE58", "\u2043"
        )) {
            assertNull(
                mark,
                books().requestedVolume(
                    "bahar $mark 2"
                )
            )
            assertNull(
                mark,
                books().requestedVolume(
                    "jild $mark 2"
                )
            )
            assertNull(
                mark,
                books().requestedVolume(
                    "$mark 2 jild"
                )
            )
            assertNull(
                mark,
                boundedBookVolumeNumber(
                    "جلد $mark 2"
                )
            )
            // Glued between digits it ranges.
            assertEquals(
                mark, setOf(3, 4, 5),
                combinedBookVolumeNumbers(
                    "jild 3${mark}5"
                )
            )
        }
        // Legit twins stay volume 2.
        assertEquals(
            2, books().requestedVolume("bahar jild-2")
        )
        assertEquals(
            2, boundedBookVolumeNumber("جلد-2")
        )
        for (mark in listOf(
            "\u066B", "\u22C5", "\u2219", "\u2E33"
        )) {
            val raw = "جلد 2${mark}5"
            assertNull(
                raw, boundedBookVolumeNumber(raw)
            )
            assertNull(
                raw,
                books().volumeNumber(
                    BookEntry(title = "Bahar $raw")
                )
            )
            assertNull(
                raw, books().requestedVolume(raw)
            )
            // Integral decimal twin is volume 2.
            assertEquals(
                mark, 2,
                boundedBookVolumeNumber(
                    "جلد 2${mark}0"
                )
            )
        }
    }

    // F4: doubleValue, mapValue fields seconds
    // integerValue, created_at_millis,
    // creationTime, $date, epochMillis.
    @Test
    fun createdAtShapes() {
        val seconds = 1_767_225_600L
        val millis = seconds * 1000L
        fun created(json: String): Long =
            LocalDataSync.parseCreatedAtMillis(
                JSONObject(json)
            )
        assertEquals(
            millis,
            created(
                "{\"createdAt\":{\"doubleValue\":" +
                    "$millis}}"
            )
        )
        assertEquals(
            millis,
            created(
                "{\"createdAt\":{\"doubleValue\":" +
                    "$seconds}}"
            )
        )
        assertEquals(
            millis,
            created(
                "{\"createdAt\":{\"mapValue\":" +
                    "{\"fields\":{\"seconds\":" +
                    "{\"integerValue\":\"$seconds\"}," +
                    "\"nanoseconds\":" +
                    "{\"integerValue\":\"0\"}}}}}"
            )
        )
        assertEquals(
            millis,
            created(
                "{\"created_at_millis\":$millis}"
            )
        )
        assertEquals(
            millis,
            created("{\"epochMillis\":$millis}")
        )
        assertEquals(
            millis,
            created("{\"creationTime\":$millis}")
        )
        assertEquals(
            millis,
            created("{\"creationTime\":$seconds}")
        )
        assertEquals(
            millis,
            created(
                "{\"creationTime\":" +
                    "\"2026-01-01T00:00:00Z\"}"
            )
        )
        assertEquals(
            millis,
            created("{\"\$date\":$millis}")
        )
        assertEquals(
            millis,
            created(
                "{\"createdAt\":{\"\$date\":$millis}}"
            )
        )
        // Garbage primary still loses to alias.
        assertEquals(
            millis,
            created(
                "{\"createdAt\":\"junk\"," +
                    "\"epochMillis\":$millis}"
            )
        )
        assertEquals(
            0L,
            created("{\"epochMillis\":\"junk\"}")
        )
    }

    // F5: talbaat/taalibaat girls,
    // taalibain/taalibeen boys. Roman
    // khawateen deliberately NOT added —
    // owner decision pending.
    @Test
    fun audienceSpellings() = runBlocking {
        for (word in listOf("talbaat", "taalibaat")) {
            assertEquals(
                word, "girls",
                books().parseAudience(word)
            )
            assertEquals(
                word, "girls",
                LocalDataSync
                    .canonicalImportAudience(word)
            )
        }
        for (word in listOf(
            "taalibain", "taalibeen"
        )) {
            assertEquals(
                word, "boys",
                books().parseAudience(word)
            )
            assertEquals(
                word, "boys",
                LocalDataSync
                    .canonicalImportAudience(word)
            )
        }
        assertNull(books().parseAudience("khawateen"))
        db.localBookDao().insertAll(
            listOf("taalibaat", "taalibain")
                .mapIndexed { i, audience ->
                    LocalBookEntity(
                        id = "aud_$i", title = "کتاب",
                        darja = "خاصہ اول",
                        audience = audience
                    )
                }
        )
        val girlsFetched = db.localBookDao()
            .searchAudienceDarja(
                buildAudienceDarjaQuery(
                    "خاصہ اول", null, "girls",
                    BookRepository.GIRLS_AUDIENCE_WORDS,
                    50
                )
            ).map { it.id }.toSet()
        assertTrue(girlsFetched.contains("aud_0"))
        assertFalse(girlsFetched.contains("aud_1"))
    }

    // F6: zariya-e-taleem, ذریعہء تعلیم,
    // instructional language/medium,
    // لغة التدريس prefixes.
    @Test
    fun languagePrefixes() {
        for ((raw, expected) in listOf(
            "zariya-e-taleem urdu" to "ur",
            "zariya-e-taleem roman urdu" to "ur",
            "ذریعہء تعلیم اردو" to "ur",
            "ذریعہء تعلیم رومن اردو" to "ur",
            "instructional language urdu" to "ur",
            "instructional medium urdu" to "ur",
            "instructional language roman urdu"
                to "ur",
            "لغة التدريس اردو" to "ur",
            "لغة التدريس رومن اردو" to "ur"
        )) {
            assertEquals(
                raw, expected,
                LocalDataSync.canonicalImportLanguage(raw)
            )
            assertEquals(
                raw, expected,
                canonicalConfigLanguage(raw)
            )
        }
        // Guards: content after the language.
        assertNull(
            canonicalConfigLanguage(
                "zariya-e-taleem urdu class"
            )
        )
        assertNull(
            canonicalConfigLanguage(
                "instructional language urdu class"
            )
        )
        assertNull(
            canonicalConfigLanguage(
                "لغة التدريس اردو کلاس"
            )
        )
    }

    // F7: $<> separators, Citation/ماخذ/مصدر
    // labels, ⦗⦘⸢⸣⸨⸩ brackets shared.
    @Test
    fun hawalaSeparatorsBracketsLabels() {
        for (sep in listOf("$", "<", ">")) {
            assertEquals(
                sep, "کتاب",
                LocalDataSync.boundedHawalaReference(
                    "حوالہ${sep}کتاب"
                )
            )
        }
        for (raw in listOf(
            "⦗حوالہ: کتاب⦘",
            "⸢حوالہ: کتاب⸣",
            "⸨حوالہ: کتاب⸩",
            "Citation: کتاب",
            "Citation number: کتاب",
            "ماخذ: کتاب",
            "مصدر: کتاب",
            "ماخذ نمبر: کتاب",
            "مصدر رقم: کتاب"
        )) {
            assertEquals(
                raw, "کتاب",
                LocalDataSync.boundedHawalaReference(raw)
            )
        }
        // Suffixed label strips colon-less.
        assertEquals(
            "book is here",
            LocalDataSync.boundedHawalaReference(
                "Citation number book is here"
            )
        )
        // Content guards.
        for (raw in listOf(
            "ماخذ کتاب",
            "مصدر کتاب",
            "Citation book is here"
        )) {
            assertEquals(
                raw, raw,
                LocalDataSync.boundedHawalaReference(raw)
            )
        }
        // Ordinal dedup reads the same table.
        assertEquals(
            books().bookDedupKey(
                BookEntry(
                    title = "Bahar part first-second"
                )
            ),
            books().bookDedupKey(
                BookEntry(
                    title =
                        "Bahar part ⦗first and second⦘"
                )
            )
        )
    }

    // F9: ⦗⸢⸨ stop linkify; validator rejects.
    @Test
    fun bracketLinkify() {
        for (mark in listOf(
            "\u2987", "\u2E22", "\u2E28"
        )) {
            assertEquals(
                mark,
                listOf("https://example.com/a"),
                linkUrls(
                    "see https://example.com/a${mark}b end"
                )
            )
            assertFalse(
                isValidHttpUrlWithHost(
                    "https://example.com/a${mark}b"
                )
            )
        }
        assertEquals(
            listOf("https://example.com/ab"),
            linkUrls("see https://example.com/ab end")
        )
    }

    // F10: year:3 / year number / darja:3 /
    // darja number / saal #3, paanchwa saal,
    // پہلا/دوسرا token words.
    @Test
    fun darjaForms() {
        for ((raw, expected) in listOf(
            "year:3" to "خاصہ اول",
            "year number 3" to "خاصہ اول",
            "darja:3" to "خاصہ اول",
            "darja number 3" to "خاصہ اول",
            "saal #3" to "خاصہ اول",
            "paanchwa saal" to "عالیہ اول"
        )) {
            assertEquals(
                raw, expected, books().parseDarja(raw)
            )
        }
        for (word in listOf("پہلا", "دوسرا")) {
            assertTrue(
                word,
                books().parseSmartFilters(
                    "$word سال کی کتاب", null
                ).bookTokens.none {
                    it == word || it == "سال"
                }
            )
        }
        assertTrue(
            books().parseSmartFilters(
                "paanchwa saal ki kitab", null
            ).bookTokens.none {
                it in setOf("paanchwa", "saal")
            }
        )
        // Guards.
        assertNull(books().parseDarja("year:9"))
        assertNull(books().parseDarja("year number"))
        assertNull(books().parseDarja("darja number"))
        assertNull(books().parseDarja("saal #9"))
    }

    // F12: caps en/em dash, superscript plus,
    // FF61 dot; daily/weekly cap aliases.
    @Test
    fun capsFoldAndAliases() {
        fun cap(raw: Any?): Int =
            AnnouncementParser.parseBoundedInt(
                raw, minVal = 1, maxVal = 10,
                defaultVal = 3
            )
        assertEquals(2, cap("2\uFF61" + "0"))
        assertEquals(2, cap("2e\u207A" + "0"))
        assertEquals(
            -2,
            AnnouncementParser.parseBoundedInt(
                "\u2013" + "2",
                minVal = -10, maxVal = 10,
                defaultVal = 3
            )
        )
        assertEquals(
            -2,
            AnnouncementParser.parseBoundedInt(
                "\u2014" + "2",
                minVal = -10, maxVal = 10,
                defaultVal = 3
            )
        )
        // Fractional twin still defaults.
        assertEquals(3, cap("2\uFF61" + "5"))
        fun parse(extra: Map<String, Any?>) =
            AnnouncementParser
                .parseAnnouncementDocument(
                    id = "a1",
                    data = mapOf(
                        "title" to "T", "body" to "B"
                    ) + extra,
                    allowInactiveOrExpired = true
                )
        for (key in listOf(
            "dailyLimit", "maxDailyShows",
            "showsPerDay"
        )) {
            assertEquals(
                key, 2,
                parse(mapOf(key to 2))?.maxShowsPerDay
            )
        }
        for (key in listOf(
            "weeklyLimit", "maxWeeklyShows",
            "showsPerWeek"
        )) {
            assertEquals(
                key, 9,
                parse(mapOf(key to 9))?.maxShowsPerWeek
            )
        }
    }

    // F13: Co/Cc-only quoted/terms prefer
    // real, string terms/ids, comment before
    // quoted element preference.
    @Test
    fun geminiPreference() {
        assertEquals(
            listOf("item_1"),
            GeminiBookSuggest.parseTitles(
                "[\"\uE000\"] [\"item_1\"]"
            )
        )
        assertEquals(
            listOf("item_1"),
            GeminiBookSuggest.parseTitles(
                "[\"\u0007\"] [\"item_1\"]"
            )
        )
        // Comment before the quoted element.
        assertEquals(
            listOf("item_1"),
            GeminiBookSuggest.parseTitles(
                "[see] [/*x*/\"item_1\"]"
            )
        )
        assertEquals(
            listOf("item_1"),
            GeminiBookSuggest.parseTitles(
                "[/* ] */ \"item_1\"]"
            )
        )
        // Co-only terms do not shadow real.
        assertEquals(
            listOf("wuzu"),
            GeminiBookSuggest.parseUnderstood(
                "{\"terms\":[\"\uE000\"],\"ids\":[]} " +
                    "{\"terms\":[\"wuzu\"]," +
                    "\"ids\":[\"item_1\"]}",
                setOf("item_1")
            ).terms
        )
        // String terms/ids read like arrays.
        val understood =
            GeminiBookSuggest.parseUnderstood(
                "{\"terms\":\"wuzu\"," +
                    "\"ids\":\"item_1\"}",
                setOf("item_1")
            )
        assertEquals(listOf("wuzu"), understood.terms)
        assertEquals(listOf("item_1"), understood.ids)
        // String form also wins preference
        // over an empty shell before it.
        assertEquals(
            listOf("wuzu"),
            GeminiBookSuggest.parseUnderstood(
                "{\"terms\":[],\"ids\":[]} " +
                    "{\"terms\":\"wuzu\"," +
                    "\"ids\":\"item_1\"}",
                setOf("item_1")
            ).terms
        )
    }

    // F14: cancel/recall/hide/suspend forms,
    // |#; normalize, syncRequest /
    // trigger_sync / resync / start_sync.
    @Test
    fun fcmForms() {
        for (type in listOf(
            "cancel", "cancelled",
            "announcement_cancelled",
            "cancel_announcement",
            "recall", "recalled",
            "announcement_recalled",
            "recall_announcement",
            "announcement|deleted",
            "announcement#deleted",
            "announcement;deleted"
        )) {
            assertEquals(
                type, "deleted",
                fcmRetractKind(mapOf("type" to type))
            )
        }
        for (type in listOf(
            "hide", "hidden",
            "announcement_hidden",
            "hide_announcement",
            "suspend", "suspended",
            "announcement_suspended",
            "suspend_announcement",
            "announcement|paused"
        )) {
            assertEquals(
                type, "paused",
                fcmRetractKind(mapOf("type" to type))
            )
        }
        // Legit twins never retract.
        assertNull(
            fcmRetractKind(mapOf("type" to "announcement"))
        )
        assertNull(
            fcmRetractKind(mapOf("action" to "link"))
        )
        for (type in listOf(
            "syncRequest", "trigger_sync",
            "resync", "start_sync"
        )) {
            assertTrue(
                type,
                fcmSyncRequested(mapOf("type" to type))
            )
            assertTrue(
                type,
                fcmSyncRequested(mapOf(type to "true"))
            )
        }
        assertFalse(
            fcmSyncRequested(mapOf("resync" to "no"))
        )
    }

    // F15: manifest string numbers fold
    // Nd/fullwidth/dot parity caps; QaConfig
    // snake_case aliases all keys.
    @Test
    fun manifestFoldAndConfigSnake() {
        fun manifestInt(raw: String): Int? =
            LocalDataSync.exactManifestInt(
                JSONObject("{\"version\":\"$raw\"}"),
                "version", 0
            )
        assertEquals(12, manifestInt("۱۲"))
        assertEquals(12, manifestInt("１２"))
        assertEquals(12, manifestInt("12٫0"))
        assertEquals(12, manifestInt("12\uFE52" + "0"))
        assertEquals(12, manifestInt("12\uFF61" + "0"))
        assertEquals(12, manifestInt("１２．０"))
        assertEquals(
            -2, manifestInt("\u2013" + "2")
        )
        assertEquals(
            -2, manifestInt("\u2014" + "2")
        )
        assertEquals(2, manifestInt("2e\u207A" + "0"))
        // Fractional still rejects; junk keeps
        // the default, like before.
        assertNull(manifestInt("12.5"))
        assertEquals(0, manifestInt("junk"))

        val config = parseQaConfigData(
            mapOf(
                "ai_enabled" to false,
                "ai_book_instruction" to "book snake",
                "ai_book_rerank_instruction" to
                    "rerank snake",
                "ai_topic_instruction" to "topic snake",
                "ai_ask_find_instruction" to
                    "find snake",
                "ai_book_topic_instruction" to
                    "book topic snake",
                "empty_state_text" to "empty snake",
                "share_label" to "share snake",
                "languages" to listOf("urdu"),
                "website_button_text" to "Visit",
                "website_url" to
                    "https://example.com"
            )
        )
        assertFalse(config.aiEnabled)
        assertEquals(
            "book snake", config.aiBookInstruction
        )
        assertEquals(
            "rerank snake",
            config.aiBookRerankInstruction
        )
        assertEquals(
            "topic snake", config.aiTopicInstruction
        )
        assertEquals(
            "find snake", config.aiAskFindInstruction
        )
        assertEquals(
            "book topic snake",
            config.aiBookTopicInstruction
        )
        assertEquals(
            "empty snake", config.emptyStateText
        )
        assertEquals("share snake", config.shareLabel)
        assertEquals(listOf("ur"), config.languages)
        assertEquals(
            "Visit", config.websiteButtonText
        )
        assertEquals(
            "https://example.com", config.websiteUrl
        )
        // Canonical present wins over snake.
        assertEquals(
            "canonical",
            parseQaConfigData(
                mapOf(
                    "emptyStateText" to "canonical",
                    "empty_state_text" to "snake"
                )
            ).emptyStateText
        )
    }

    // F16: پرچہ/پرچے/parcha past paper,
    // کتاب/kitaab book, sharha/sharaah sharh
    // — canonical + query.
    @Test
    fun typeSynonyms() {
        for (raw in listOf("پرچہ", "پرچے", "parcha")) {
            assertEquals(
                raw, "past_paper",
                canonicalBookType(raw)
            )
            assertEquals(
                raw, "past_paper",
                LocalDataSync.canonicalImportType(raw)
            )
            assertEquals(
                raw, "past_paper",
                books().requestedType(raw)
            )
        }
        for (raw in listOf("کتاب", "kitaab")) {
            assertEquals(
                raw, "book", canonicalBookType(raw)
            )
            assertEquals(
                raw, "book",
                LocalDataSync.canonicalImportType(raw)
            )
        }
        // Bare کتاب in a phrase is no hard
        // type filter (Round 45 guard kept).
        assertNull(books().requestedType("حلال کتاب"))
        for (raw in listOf("sharha", "sharaah")) {
            assertEquals(
                raw, "sharh", canonicalBookType(raw)
            )
            assertEquals(
                raw, "sharh",
                LocalDataSync.canonicalImportType(raw)
            )
            assertEquals(
                raw, "sharh",
                books().requestedType("bahar $raw")
            )
        }
    }
}
