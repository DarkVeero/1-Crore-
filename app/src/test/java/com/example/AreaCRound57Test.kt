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

// Round 57 Area C regression tests (written, not
// run here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound57Test {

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

    // F2: [now:now] / [now=now] / [now\now] /
    // [now/now], line-comment and nested-comment
    // ';' forms — malformed ranks 0, org.json
    // parity. Legit separators stay fresh.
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
            "{\"timestamps\":[$now:$now]}",
            "{\"timestamps\":[$now=$now]}",
            "{\"timestamps\":[$now\\$now]}",
            "{\"timestamps\":[$now/$now]}",
            "{\"timestamps\":[$now $now]}",
            // Line comment hides the ';' —
            // no separator between elements.
            "{\"timestamps\":[$now //;\n$now]}",
            "{\"timestamps\":[$now #;\n$now]}",
            // ';' where an element belongs,
            // after a line comment.
            "{\"timestamps\":[//x\n;$now]}",
            "{\"timestamps\":[#x\n;$now]}",
            "{\"timestamps\":[//x\r;$now]}",
            // Nested comment ends at the
            // first */ — the ';' after it
            // is where an element belongs.
            "{\"timestamps\":[/* /* */;$now]}",
            "{\"timestamps\":[$now,/* /* */;$now]}",
            // Line comment ate the closer.
            "{\"timestamps\":[$now //x]}",
            "{\"timestamps\":[$now}]}"
        )) {
            assertEquals(raw, 0L, arrayStamp(raw))
        }
        for (raw in listOf(
            "{\"timestamps\":[$now]}",
            "{\"timestamps\":[$now,$now]}",
            "{\"timestamps\":[$now;$now]}",
            "{\"timestamps\":[$now,]}",
            "{\"timestamps\":[$now;]}",
            "{\"timestamps\":[//x\n$now]}",
            "{\"timestamps\":[#x\r$now]}",
            "{\"timestamps\":[$now //x\n;$now]}",
            "{\"timestamps\":[$now;/*x*/$now]}",
            "{\"timestamps\":[/* /* ; */$now]}",
            "{\"timestamps\":[$now /* /* */;$now]}"
        )) {
            assertEquals(raw, now, arrayStamp(raw))
        }
    }

    // F9: closers ⦘⸣⸩ and ⟦⟧⟨⟩⦃⦄⁅⁆ stop
    // linkify; the validator rejects both.
    @Test
    fun bracketLinkify() {
        for (mark in listOf(
            "\u2988", "\u2E23", "\u2E29",
            "\u27E6", "\u27E7", "\u27E8",
            "\u27E9", "\u2983", "\u2984",
            "\u2045", "\u2046"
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

    // F10: درجہ ۳/نمبر/:, سال #۳/=۳,
    // year=3/darja=3/saal=3/year.3/year num 3,
    // oblique tokens, new Roman saal forms.
    @Test
    fun darjaForms() {
        for ((raw, expected) in listOf(
            "درجہ ۳" to "خاصہ اول",
            "درجہ نمبر ۳" to "خاصہ اول",
            "درجہ:۳" to "خاصہ اول",
            "درجہ 3" to "خاصہ اول",
            "سال #۳" to "خاصہ اول",
            "سال =۳" to "خاصہ اول",
            "year=3" to "خاصہ اول",
            "darja=3" to "خاصہ اول",
            "saal=3" to "خاصہ اول",
            "year.3" to "خاصہ اول",
            "year num 3" to "خاصہ اول",
            "paanchwe saal" to "عالیہ اول",
            "paanchwan saal" to "عالیہ اول",
            "saatwaan saal" to "عالمیہ اول",
            "aathwaan saal" to "عالمیہ دوم",
            "tisra saal" to "خاصہ اول",
            "chotha saal" to "خاصہ دوم"
        )) {
            assertEquals(
                raw, expected, books().parseDarja(raw)
            )
        }
        for (word in listOf(
            "پہلے", "دوسرے", "تیسرے",
            "چوتھے", "چھٹے"
        )) {
            assertTrue(
                word,
                books().parseSmartFilters(
                    "$word سال کی کتاب", null
                ).bookTokens.none {
                    it == word || it == "سال"
                }
            )
        }
        for (word in listOf(
            "paanchwe", "paanchwan",
            "saatwaan", "aathwaan",
            "tisra", "chotha"
        )) {
            assertTrue(
                word,
                books().parseSmartFilters(
                    "$word saal ki kitab", null
                ).bookTokens.none {
                    it == word || it == "saal"
                }
            )
        }
        // Guards.
        assertNull(books().parseDarja("درجہ ۹"))
        assertNull(books().parseDarja("year=9"))
        assertNull(books().parseDarja("year num"))
        assertNull(books().parseDarja("سال #۹"))
    }

    // F16: kitab canonical + token,
    // parche/parchay, پرچوں/کتابیں/شرحیں,
    // shuroohat.
    @Test
    fun typeSynonyms() {
        for (raw in listOf(
            "parche", "parchay", "پرچوں"
        )) {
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
        for (raw in listOf("kitab", "کتابیں")) {
            assertEquals(
                raw, "book", canonicalBookType(raw)
            )
            assertEquals(
                raw, "book",
                LocalDataSync.canonicalImportType(raw)
            )
        }
        // kitab is a type token: it leaves
        // bookTokens, and bare kitab asks
        // no hard type filter.
        assertTrue(
            books().parseSmartFilters(
                "bahar kitab ke notes", null
            ).bookTokens.none { it == "kitab" }
        )
        assertNull(books().requestedType("kitab"))
        assertNull(books().requestedType("حلال کتاب"))
        for (raw in listOf("shuroohat", "شرحیں")) {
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

    // F1: laykar/layke/se laykar/se layke/
    // se-lay-ke/se-le-ke/se-le-kr/se-lay-kar/
    // bare lay-kar/lay-ke/le-kr — digit +
    // ordinal + dedup. F3: minus
    // 2E3A/3B/40/2796/00AD, dots
    // 2022/0387/2E30/2E32.
    @Test
    fun volumeLayKarSpellings() {
        for (raw in listOf(
            "jild 3 laykar 5 tak",
            "jild 3 layke 5 tak",
            "jild 3 se laykar 5 tak",
            "jild 3 se layke 5 tak",
            "jild 3 se-lay-ke 5 tak",
            "jild 3 se-le-ke 5 tak",
            "jild 3 se-le-kr 5 tak",
            "jild 3 se-lay-kar 5 tak",
            "jild 3 lay-kar 5 tak",
            "jild 3 lay-ke 5 tak",
            "jild 3 le-kr 5 tak"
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
            "hissa awwal laykar soum tak",
            "hissa awwal layke soum tak",
            "hissa awwal se laykar soum tak",
            "hissa awwal se layke soum tak",
            "hissa awwal se-lay-ke soum tak",
            "hissa awwal se-le-ke soum tak",
            "hissa awwal se-le-kr soum tak",
            "hissa awwal se-lay-kar soum tak",
            "hissa awwal lay-kar soum tak",
            "hissa awwal lay-ke soum tak",
            "hissa awwal le-kr soum tak",
            "awwal laykar soum tak hissa",
            "awwal se-lay-ke soum tak hissa"
        )) {
            assertEquals(
                raw, setOf(1, 2, 3),
                ordinalPairBookVolumeNumbers(raw)
            )
            assertEquals(
                raw,
                books().bookDedupKey(
                    BookEntry(
                        title = "Bahar part first-third"
                    )
                ),
                books().bookDedupKey(
                    BookEntry(
                        title = "Bahar $raw"
                    )
                )
            )
        }
        assertEquals(
            setOf(3, 4, 5),
            combinedBookVolumeNumbers("3 laykar 5")
        )
        assertEquals(
            3,
            books().requestedVolume(
                "jild 3 laykar aaya"
            )
        )
    }

    @Test
    fun volumeMinusAndDots() {
        for (mark in listOf(
            "\u2E3A", "\u2E3B", "\u2E40",
            "\u2796", "\u00AD"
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
        for (mark in listOf(
            "\u2022", "\u0387", "\u2E30", "\u2E32"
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
            assertEquals(
                mark, 2,
                boundedBookVolumeNumber(
                    "جلد 2${mark}0"
                )
            )
        }
    }

    // F12/F15: caps/manifest minus/dot parity
    // with the volume family, No/Nl cap,
    // subscript plus, snake cap aliases.
    @Test
    fun capsManifestParity() {
        fun cap(raw: Any?): Int =
            AnnouncementParser.parseBoundedInt(
                raw, minVal = -10, maxVal = 20,
                defaultVal = 3
            )
        fun manifestInt(raw: String): Int? =
            LocalDataSync.exactManifestInt(
                JSONObject("{\"version\":\"$raw\"}"),
                "version", 0
            )
        for (mark in listOf(
            "\u2010", "\u2011", "\u2012",
            "\u2013", "\u2014", "\u2015",
            "\uFE58", "\u2043", "\u2E3A",
            "\u2E3B", "\u2E40", "\u2796",
            "\u00AD", "\u2212", "\uFF0D",
            "\uFE63", "\u207B", "\u208B"
        )) {
            assertEquals(mark, -2, cap("${mark}2"))
            assertEquals(
                mark, -2, manifestInt("${mark}2")
            )
        }
        for (mark in listOf(
            "\u066B", "\uFF0E", "\u2024",
            "\u3002", "\u00B7", "\uFE52",
            "\uFF61", "\u30FB", "\u2027",
            "\uFF65", "\u2E31", "\u22C5",
            "\u2219", "\u2E33", "\u2022",
            "\u0387", "\u2E30", "\u2E32"
        )) {
            assertEquals(
                mark, 2, cap("2${mark}0")
            )
            assertEquals(
                mark, 12, manifestInt("12${mark}0")
            )
            // Fractional still defaults/rejects.
            assertEquals(
                mark, 3, cap("2${mark}5")
            )
            assertNull(manifestInt("12${mark}5"))
        }
        // No/Nl cap + manifest, subscript plus.
        assertEquals(2, cap("\u00B2"))
        assertEquals(1, cap("\u2460"))
        assertEquals(12, cap("\u216B"))
        assertEquals(2, manifestInt("\u00B2"))
        assertEquals(12, manifestInt("\u216B"))
        assertEquals(2, cap("2e\u208A" + "0"))
        assertEquals(2, manifestInt("2e\u208A" + "0"))
        // Snake cap aliases.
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
            "daily_cap", "max_per_day",
            "daily_limit", "max_daily_shows",
            "shows_per_day"
        )) {
            assertEquals(
                key, 2,
                parse(mapOf(key to 2))?.maxShowsPerDay
            )
        }
        for (key in listOf(
            "weekly_cap", "max_per_week",
            "weekly_limit", "max_weekly_shows",
            "shows_per_week"
        )) {
            assertEquals(
                key, 9,
                parse(mapOf(key to 9))?.maxShowsPerWeek
            )
        }
    }

    // F13: Mn/Me/NBSP/Braille/punct-only
    // prefer real, line comment CR quoted,
    // comma string terms/ids split, key
    // aliases term/keywords/searchTerms/
    // id/itemIds.
    @Test
    fun geminiPreference() {
        for (shell in listOf(
            "\u0301", "\u20DD", "\u00A0",
            "\u2800", "...", "---"
        )) {
            assertEquals(
                shell,
                listOf("item_1"),
                GeminiBookSuggest.parseTitles(
                    "[\"$shell\"] [\"item_1\"]"
                )
            )
            assertEquals(
                shell,
                listOf("wuzu"),
                GeminiBookSuggest.parseUnderstood(
                    "{\"terms\":[\"$shell\"]," +
                        "\"ids\":[]} " +
                        "{\"terms\":[\"wuzu\"]," +
                        "\"ids\":[\"item_1\"]}",
                    setOf("item_1")
                ).terms
            )
        }
        // Line comment CR before quoted.
        assertEquals(
            listOf("item_1"),
            GeminiBookSuggest.parseTitles(
                "[see] [//x\r\"item_1\"]"
            )
        )
        assertEquals(
            listOf("item_1"),
            GeminiBookSuggest.parseTitles(
                "[see] [#x\r\"item_1\"]"
            )
        )
        // Comma string terms/ids split.
        val comma = GeminiBookSuggest.parseUnderstood(
            "{\"terms\":\"wuzu,namaz\"," +
                "\"ids\":\"item_1,item_2\"}",
            setOf("item_1", "item_2")
        )
        assertEquals(
            listOf("wuzu", "namaz"), comma.terms
        )
        assertEquals(
            listOf("item_1", "item_2"), comma.ids
        )
        // Key aliases.
        for (key in listOf(
            "term", "keywords", "searchTerms"
        )) {
            assertEquals(
                key, listOf("wuzu"),
                GeminiBookSuggest.parseUnderstood(
                    "{\"$key\":[\"wuzu\"]," +
                        "\"ids\":[\"item_1\"]}",
                    setOf("item_1")
                ).terms
            )
        }
        for (key in listOf("id", "itemIds")) {
            assertEquals(
                key, listOf("item_1"),
                GeminiBookSuggest.parseUnderstood(
                    "{\"terms\":[\"wuzu\"]," +
                        "\"$key\":[\"item_1\"]}",
                    setOf("item_1")
                ).ids
            )
            assertEquals(
                key, listOf("item_1"),
                GeminiBookSuggest.parseUnderstood(
                    "{\"terms\":\"wuzu\"," +
                        "\"$key\":\"item_1\"}",
                    setOf("item_1")
                ).ids
            )
        }
        // Shell alias never shadows real.
        assertEquals(
            listOf("wuzu"),
            GeminiBookSuggest.parseUnderstood(
                "{\"terms\":[\"...\"]," +
                    "\"keywords\":[\"wuzu\"]," +
                    "\"ids\":[]," +
                    "\"itemIds\":[\"item_1\"]}",
                setOf("item_1")
            ).terms
        )
    }

    // F14: separators \+=@,~(), verbs
    // archive/disable/revoke/expire/void/
    // freeze/on_hold, sync refresh/reload/
    // fetch/update/sync_data/data_sync/
    // force_refresh, flag enable/active/ok/
    // run. deactivate untouched.
    @Test
    fun fcmForms() {
        for (sep in listOf(
            "\\", "+", "=", "@", ",", "~",
            "(", ")"
        )) {
            assertEquals(
                sep, "deleted",
                fcmRetractKind(
                    mapOf(
                        "type" to
                            "announcement${sep}deleted"
                    )
                )
            )
        }
        for (type in listOf(
            "archive", "archived",
            "announcement_archived",
            "archive_announcement",
            "revoke", "revoked",
            "announcement_revoked",
            "revoke_announcement",
            "expire", "expired",
            "announcement_expired",
            "expire_announcement",
            "void", "voided",
            "announcement_voided",
            "void_announcement"
        )) {
            assertEquals(
                type, "deleted",
                fcmRetractKind(mapOf("type" to type))
            )
        }
        for (type in listOf(
            "disable", "disabled",
            "announcement_disabled",
            "disable_announcement",
            "freeze", "frozen",
            "announcement_frozen",
            "freeze_announcement",
            "on_hold", "announcement_on_hold",
            "on-hold", "announcement-on-hold"
        )) {
            assertEquals(
                type, "paused",
                fcmRetractKind(mapOf("type" to type))
            )
        }
        // deactivate: owner decision pending,
        // deliberately untouched.
        assertNull(
            fcmRetractKind(
                mapOf("type" to "deactivate")
            )
        )
        assertNull(
            fcmRetractKind(
                mapOf("type" to "announcement")
            )
        )
        for (type in listOf(
            "refresh", "reload", "fetch",
            "update", "sync_data", "data_sync",
            "force_refresh"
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
        for (value in listOf(
            "enable", "active", "ok", "run"
        )) {
            assertTrue(
                value,
                fcmSyncRequested(
                    mapOf("sync" to value)
                )
            )
        }
        assertFalse(
            fcmSyncRequested(mapOf("sync" to "no"))
        )
    }

    // F4: Nd string, epoch_millis/
    // createdMillis/creation_time/
    // created_time/dateCreated/insertedAt/
    // addedAt, nested millis/epochMillis/
    // sec+nsec, mapValue stringValue seconds.
    @Test
    fun createdAtShapes() {
        val seconds = 1_767_225_600L
        val millis = seconds * 1000L
        fun created(json: String): Long =
            LocalDataSync.parseCreatedAtMillis(
                JSONObject(json)
            )
        val ndMillis = millis.toString().map {
            '۰' + (it - '0')
        }.joinToString("")
        assertEquals(
            millis,
            created("{\"createdAt\":\"$ndMillis\"}")
        )
        for (key in listOf(
            "epoch_millis", "createdMillis"
        )) {
            assertEquals(
                key, millis,
                created("{\"$key\":$millis}")
            )
        }
        for (key in listOf(
            "creation_time", "created_time",
            "dateCreated", "insertedAt",
            "addedAt"
        )) {
            assertEquals(
                key, millis,
                created("{\"$key\":$millis}")
            )
            assertEquals(
                key, millis,
                created("{\"$key\":$seconds}")
            )
            assertEquals(
                key, millis,
                created(
                    "{\"$key\":" +
                        "\"2026-01-01T00:00:00Z\"}"
                )
            )
        }
        assertEquals(
            millis,
            created(
                "{\"createdAt\":{\"millis\":" +
                    "$millis}}"
            )
        )
        assertEquals(
            millis,
            created(
                "{\"createdAt\":{\"epochMillis\":" +
                    "$millis}}"
            )
        )
        assertEquals(
            millis + 500L,
            created(
                "{\"createdAt\":{\"sec\":$seconds," +
                    "\"nsec\":500000000}}"
            )
        )
        assertEquals(
            millis,
            created(
                "{\"createdAt\":{\"mapValue\":" +
                    "{\"fields\":{\"seconds\":" +
                    "{\"stringValue\":\"$seconds\"}," +
                    "\"nanoseconds\":" +
                    "{\"stringValue\":\"0\"}}}}}"
            )
        )
        assertEquals(
            0L,
            created("{\"insertedAt\":\"junk\"}")
        )
    }

    // F5: taalibin/talabah/tulaba boys,
    // taaliba/talibah girls. khawateen
    // untouched. F6: zariya-e-taaleem/
    // وسيلة التعليم/لغة الدراسة/language of
    // teaching/educational medium/arbi/
    // arabiya/inglish/urdhu.
    @Test
    fun audienceAndLanguage() = runBlocking {
        for (word in listOf(
            "taalibin", "talabah", "tulaba"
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
        for (word in listOf("taaliba", "talibah")) {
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
        assertNull(books().parseAudience("khawateen"))
        db.localBookDao().insertAll(
            listOf("taaliba", "taalibin")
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

        for ((raw, expected) in listOf(
            "zariya-e-taaleem urdu" to "ur",
            "zariya-e-taaleem roman urdu" to "ur",
            "وسيلة التعليم اردو" to "ur",
            "وسيلة التعليم رومن اردو" to "ur",
            "لغة الدراسة اردو" to "ur",
            "language of teaching urdu" to "ur",
            "language of teaching roman urdu"
                to "ur",
            "educational medium urdu" to "ur",
            "educational medium roman urdu"
                to "ur",
            "arbi" to "ar",
            "arabiya" to "ar",
            "inglish" to "en",
            "urdhu" to "ur"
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
        assertNull(
            canonicalConfigLanguage(
                "zariya-e-taaleem urdu class"
            )
        )
        assertNull(
            canonicalConfigLanguage(
                "educational medium urdu class"
            )
        )
    }

    // F7: hawala brackets shared, separators
    // '"`÷×…, labels المراجع/مصادر/ماخذات/
    // حوالے/Bibliography/کتابیات.
    @Test
    fun hawalaBracketsSeparatorsLabels() {
        val pairs = listOf(
            "\u2989" to "\u298A",
            "\u298B" to "\u298C",
            "\u298D" to "\u298E",
            "\u298F" to "\u2990",
            "\u2991" to "\u2992",
            "\u2993" to "\u2994",
            "\u2995" to "\u2996",
            "\u2999" to "\u299A",
            "\u2045" to "\u2046",
            "\u2308" to "\u2309",
            "\u230A" to "\u230B",
            "\u2E02" to "\u2E03",
            "\u2E04" to "\u2E05",
            "\u2E09" to "\u2E0A",
            "\u2E0C" to "\u2E0D",
            "\u2E1C" to "\u2E1D",
            "\u2E20" to "\u2E21"
        )
        val plainList = books().bookDedupKey(
            BookEntry(
                title = "Bahar part first and second"
            )
        )
        for ((open, close) in pairs) {
            assertEquals(
                open, "کتاب",
                LocalDataSync.boundedHawalaReference(
                    "${open}حوالہ: کتاب$close"
                )
            )
            assertEquals(
                open, plainList,
                books().bookDedupKey(
                    BookEntry(
                        title = "Bahar part " +
                            "${open}first and second$close"
                    )
                )
            )
        }
        for (sep in listOf(
            "\"", "'", "`", "÷", "×", "…"
        )) {
            assertEquals(
                sep, "کتاب",
                LocalDataSync.boundedHawalaReference(
                    "حوالہ${sep}کتاب"
                )
            )
        }
        for (raw in listOf(
            "المراجع: کتاب",
            "مصادر: کتاب",
            "ماخذات: کتاب",
            "حوالے: کتاب",
            "Bibliography: کتاب",
            "کتابیات: کتاب",
            "المراجع رقم: کتاب",
            "مصادر نمبر: کتاب",
            "Bibliography number: کتاب"
        )) {
            assertEquals(
                raw, "کتاب",
                LocalDataSync.boundedHawalaReference(raw)
            )
        }
        assertEquals(
            "book is here",
            LocalDataSync.boundedHawalaReference(
                "Bibliography number book is here"
            )
        )
        // Content guards: bare label keeps whole.
        for (raw in listOf(
            "المراجع کتاب",
            "مصادر کتاب",
            "حوالے کتاب",
            "Bibliography book is here",
            "کتابیات کتاب"
        )) {
            assertEquals(
                raw, raw,
                LocalDataSync.boundedHawalaReference(raw)
            )
        }
    }

    // QaConfig languages/keys/kebab already
    // landed in 57A — verify, no redo.
    @Test
    fun qaConfig57AVerify() {
        assertEquals(
            listOf("ur", "en"),
            parseQaConfigData(
                mapOf("languages" to "urdu,en")
            ).languages
        )
        assertEquals(
            listOf("ur"),
            parseQaConfigData(
                mapOf(
                    "supported_languages" to
                        listOf("urdu")
                )
            ).languages
        )
        assertEquals(
            listOf("ar"),
            parseQaConfigData(
                mapOf("language" to "arabic")
            ).languages
        )
        assertEquals(
            "kebab",
            parseQaConfigData(
                mapOf("empty-state-text" to "kebab")
            ).emptyStateText
        )
        assertFalse(
            parseQaConfigData(
                mapOf("ai-enabled" to false)
            ).aiEnabled
        )
    }
}
