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
import com.example.qa.canonicalConfigLanguage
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

// Round 55 Area C regression tests (written, not
// run here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound55Test {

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

    // F1: se-le-kar spellings — digit and
    // ordinal ranges, import preserves, dedup.
    @Test
    fun volumeSeLeKarSpellings() {
        for (raw in listOf(
            "jild 3 se-le-kar 5 tak",
            "jild 3 se le ke 5 tak",
            "jild 3 se lay kr 5 tak",
            "jild 3 se le-kar 5 tak",
            "jild 3 se lekr 5 tak",
            "جلد 3 سے لیکے 5 تک",
            "jild 3 le ke 5 tak",
            "3 se le ke 5"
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
        }
        for (raw in listOf(
            "hissa awwal se-le-kar soum tak",
            "hissa awwal se le ke soum tak",
            "awwal se le ke soum tak hissa",
            "hissa awwal se lay kr soum tak",
            "awwal se lay kr soum tak hissa",
            "hissa awwal se lekr soum tak",
            "awwal se lekr soum tak hissa",
            "حصہ اول سے لیکے سوم تک",
            "اول سے لیکے سوم تک حصہ",
            "hissa awwal le ke soum tak",
            "awwal le ke soum tak hissa"
        )) {
            assertEquals(
                raw, setOf(1, 2, 3),
                ordinalPairBookVolumeNumbers(raw)
            )
        }
        // Dedup twins meet.
        assertEquals(
            books().bookDedupKey(
                BookEntry(title = "Bahar jild 3-5")
            ),
            books().bookDedupKey(
                BookEntry(
                    title = "Bahar jild 3 se le ke 5 tak"
                )
            )
        )
        assertEquals(
            books().bookDedupKey(
                BookEntry(
                    title = "Bahar part first-third"
                )
            ),
            books().bookDedupKey(
                BookEntry(
                    title = "Bahar hissa awwal " +
                        "se-le-kar soum tak"
                )
            )
        )
        // Guard: no digit after the phrase.
        assertEquals(
            3,
            books().requestedVolume(
                "jild 3 le ke aaya"
            )
        )
        assertEquals(
            3,
            books().requestedVolume(
                "jild 3 se le ke aaya"
            )
        )
    }

    // F2: a delimiter where an array element
    // belongs is malformed — rank 0, parity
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
            "{\"timestamps\":[;$now]}",
            "{\"timestamps\":[/$now]}",
            "{\"timestamps\":[=$now]}",
            "{\"timestamps\":[#$now]}",
            "{\"timestamps\":[$now,;$now]}"
        )) {
            assertEquals(raw, 0L, arrayStamp(raw))
        }
        // Legit twins stay fresh, ';' between
        // elements is the org.json separator.
        assertEquals(
            now,
            arrayStamp("{\"timestamps\":[$now]}")
        )
        assertEquals(
            now,
            arrayStamp("{\"timestamps\":[$now;$now]}")
        )
        assertEquals(
            now,
            arrayStamp("{\"timestamps\":[$now,$now]}")
        )
    }

    // F3: spaced small-minus / en-dash signs
    // like '-': no volume. F8: dot variants.
    @Test
    fun volumeSpacedMinusAndDots() {
        assertNull(
            books().requestedVolume("bahar \uFE63 2")
        )
        assertNull(
            books().requestedVolume("jild \uFE63 2")
        )
        assertNull(
            books().requestedVolume("\u2013 2 jild")
        )
        assertNull(
            books().requestedVolume("bahar \u2013 2")
        )
        assertNull(
            boundedBookVolumeNumber("جلد \uFE63 2")
        )
        assertNull(
            books().volumeNumber(
                BookEntry(title = "Bahar jild \uFE63 2")
            )
        )
        // Legit twins stay volume 2.
        assertEquals(
            2, books().requestedVolume("bahar jild-2")
        )
        assertEquals(
            2, books().requestedVolume("bahar 2")
        )
        assertEquals(
            2, boundedBookVolumeNumber("جلد-2")
        )
        for (raw in listOf(
            "جلد 2\u2027" + "5",
            "جلد 2\uFF65" + "5",
            "جلد 2\u2E31" + "5"
        )) {
            assertNull(raw, boundedBookVolumeNumber(raw))
            assertNull(
                raw,
                books().volumeNumber(
                    BookEntry(title = "Bahar $raw")
                )
            )
            assertNull(
                raw, books().requestedVolume(raw)
            )
        }
        assertEquals(
            2,
            boundedBookVolumeNumber("جلد 2\u2027" + "0")
        )
    }

    // F4: mega seconds reject (alias wins);
    // integerValue/stringValue wrappers and
    // the top-level created_at alias read.
    @Test
    fun createdAtMegaAndWrappers() {
        val seconds = 1_767_225_600L
        val millis = seconds * 1000L
        val mega = 999_999_999_999L
        fun created(json: String): Long =
            LocalDataSync.parseCreatedAtMillis(
                JSONObject(json)
            )
        // Saturated seconds no longer shadow
        // the real alias.
        assertEquals(
            millis,
            created(
                "{\"createdAt\":{\"seconds\":$mega}," +
                    "\"created_at\":$millis}"
            )
        )
        assertEquals(
            millis,
            created(
                "{\"createdAt\":{\"seconds\":$mega," +
                    "\"_seconds\":$seconds}}"
            )
        )
        assertEquals(
            0L,
            created(
                "{\"createdAt\":{\"seconds\":$mega}}"
            )
        )
        // REST wrappers.
        assertEquals(
            millis,
            created(
                "{\"createdAt\":{\"integerValue\":" +
                    "\"$millis\"}}"
            )
        )
        assertEquals(
            millis,
            created(
                "{\"createdAt\":{\"integerValue\":" +
                    "\"$seconds\"}}"
            )
        )
        assertEquals(
            millis,
            created(
                "{\"createdAt\":{\"stringValue\":" +
                    "\"2026-01-01T00:00:00Z\"}}"
            )
        )
        // Top-level created_at, both magnitudes.
        assertEquals(
            millis,
            created("{\"created_at\":$millis}")
        )
        assertEquals(
            millis,
            created("{\"created_at\":$seconds}")
        )
        // Legit primary still wins.
        assertEquals(
            millis,
            created(
                "{\"createdAt\":$millis," +
                    "\"created_at\":$seconds}"
            )
        )
    }

    // F5: talibain is boys everywhere.
    // Roman khawateen deliberately NOT added
    // — adult-audience naming is an owner
    // decision pending.
    @Test
    fun audienceTalibain() = runBlocking {
        assertEquals(
            "boys", books().parseAudience("talibain")
        )
        assertEquals(
            "boys",
            LocalDataSync
                .canonicalImportAudience("talibain")
        )
        assertNull(books().parseAudience("khawateen"))
        assertEquals(
            "khawateen",
            LocalDataSync
                .canonicalImportAudience("khawateen")
        )
        db.localBookDao().insertAll(
            listOf("talibain", "khawateen")
                .mapIndexed { i, audience ->
                    LocalBookEntity(
                        id = "aud_$i", title = "کتاب",
                        darja = "خاصہ اول",
                        audience = audience
                    )
                }
        )
        val boysFetched = db.localBookDao()
            .searchAudienceDarja(
                buildAudienceDarjaQuery(
                    "خاصہ اول", null, "boys",
                    BookRepository.BOYS_AUDIENCE_WORDS,
                    50
                )
            ).map { it.id }.toSet()
        assertTrue(boysFetched.contains("aud_0"))
        assertFalse(boysFetched.contains("aud_1"))
    }

    // F6: medium-of-instruction prefixes,
    // roman-urdu tails included.
    @Test
    fun languagePrefixes() {
        for ((raw, expected) in listOf(
            "ذریعہ تعلیم رومن اردو" to "ur",
            "لغة التعليم رومن اردو" to "ur",
            "instruction language urdu" to "ur",
            "instruction medium urdu" to "ur",
            "instruction language roman urdu" to "ur",
            "teaching medium urdu" to "ur",
            "zariya taleem urdu" to "ur",
            "zariya taleem roman urdu" to "ur"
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
                "instruction language urdu class"
            )
        )
        assertNull(
            canonicalConfigLanguage(
                "zariya taleem urdu class"
            )
        )
        assertNull(
            canonicalConfigLanguage(
                "ذریعہ تعلیم رومن اردو کلاس"
            )
        )
    }

    // F7: small separators + bracket
    // ornaments in the ONE shared table.
    // F11: hawala label variants.
    @Test
    fun hawalaSeparatorsBracketsLabels() {
        for (sep in listOf(
            "\uFE64", "\uFE65", "\uFE69"
        )) {
            assertEquals(
                sep, "کتاب",
                LocalDataSync.boundedHawalaReference(
                    "حوالہ${sep}کتاب"
                )
            )
        }
        for (raw in listOf(
            "❬حوالہ: کتاب❭",
            "❮حوالہ: کتاب❯",
            "❰حوالہ: کتاب❱",
            "❲حوالہ: کتاب❳",
            "❴حوالہ: کتاب❵",
            // F11
            "Ref. no: کتاب",
            "Source number: کتاب",
            "مرجع: کتاب",
            "المرجع نمبر: کتاب",
            "مرجع نمبر: کتاب"
        )) {
            assertEquals(
                raw, "کتاب",
                LocalDataSync.boundedHawalaReference(raw)
            )
        }
        // Suffixed labels strip colon-less.
        assertEquals(
            "book is here",
            LocalDataSync.boundedHawalaReference(
                "Source number book is here"
            )
        )
        // Content guards.
        for (raw in listOf(
            "مرجع کتاب",
            "Source book is here"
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
                        "Bahar part ❬first and second❭"
                )
            )
        )
    }

    // F9: bracket ornaments stop linkify;
    // the validator rejects them.
    @Test
    fun ornamentLinkify() {
        for (mark in listOf(
            "\u276C", "\u276A", "\u2768", "\u2774"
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

    // F10: darja year/saal forms + Urdu
    // token words leave the book tokens.
    @Test
    fun darjaForms() {
        for ((raw, expected) in listOf(
            "3rd year" to "خاصہ اول",
            "saal:3" to "خاصہ اول",
            "saal number 3" to "خاصہ اول",
            "سال نمبر ۳" to "خاصہ اول",
            "paanchvi saal" to "عالیہ اول"
        )) {
            assertEquals(
                raw, expected, books().parseDarja(raw)
            )
        }
        // آ folds to ا in the token view.
        for ((word, folded) in listOf(
            "تیسرا" to "تیسرا", "چوتھا" to "چوتھا",
            "پانچواں" to "پانچواں",
            "پانچویں" to "پانچویں",
            "چھٹا" to "چھٹا", "ساتواں" to "ساتواں",
            "ساتویں" to "ساتویں",
            "آٹھواں" to "اٹھواں",
            "آٹھویں" to "اٹھویں"
        )) {
            assertTrue(
                word,
                books().parseSmartFilters(
                    "$word سال کی کتاب", null
                ).bookTokens.none {
                    it == folded || it == "سال"
                }
            )
        }
        assertTrue(
            books().parseSmartFilters(
                "paanchvi saal ki kitab", null
            ).bookTokens.none {
                it in setOf("paanchvi", "saal")
            }
        )
        // Guards.
        assertNull(books().parseDarja("saal:9"))
        assertNull(books().parseDarja("saal number"))
    }

    // F12: caps fold FE52/FE62/superscript
    // minus, exponent sign included.
    @Test
    fun capsFold() {
        fun cap(raw: Any?): Int =
            AnnouncementParser.parseBoundedInt(
                raw, minVal = 1, maxVal = 10,
                defaultVal = 3
            )
        assertEquals(2, cap("2\uFE52" + "0"))
        assertEquals(2, cap("\uFE62" + "2"))
        assertEquals(2, cap("2e\uFE62" + "0"))
        assertEquals(
            -2,
            AnnouncementParser.parseBoundedInt(
                "\u207B" + "2",
                minVal = -10, maxVal = 10,
                defaultVal = 3
            )
        )
        // Fractional twin still defaults.
        assertEquals(3, cap("2\uFE52" + "5"))
    }

    // F13: Gemini empty/Cn-only/unknown
    // preference; don't is not quoted.
    @Test
    fun geminiPreference() {
        assertEquals(
            listOf("item_1"),
            GeminiBookSuggest.parseTitles(
                "[\"\"] [\"item_1\"]"
            )
        )
        assertEquals(
            listOf("item_1"),
            GeminiBookSuggest.parseTitles(
                "[''] ['item_1']"
            )
        )
        assertEquals(
            listOf("item_1"),
            GeminiBookSuggest.parseTitles(
                "[don't] ['item_1']"
            )
        )
        // Unquoted-only reply still reads.
        assertEquals(
            listOf("don't"),
            GeminiBookSuggest.parseTitles("[don't]")
        )
        // Cn-only terms do not shadow real ones.
        assertEquals(
            listOf("wuzu"),
            GeminiBookSuggest.parseUnderstood(
                "{\"terms\":[\"\u0378\"],\"ids\":[]} " +
                    "{\"terms\":[\"wuzu\"]," +
                    "\"ids\":[\"item_1\"]}",
                setOf("item_1")
            ).terms
        )
        // Unknown ids alone do not shadow a
        // later object with known ids.
        assertEquals(
            listOf("item_1"),
            GeminiBookSuggest.parseUnderstood(
                "{\"terms\":[],\"ids\":[\"fake_9\"]} " +
                    "{\"terms\":[\"wuzu\"]," +
                    "\"ids\":[\"item_1\"]}",
                setOf("item_1")
            ).ids
        )
    }

    // F14: FCM retract/sync forms, colon
    // normalisation included.
    @Test
    fun fcmForms() {
        for (type in listOf(
            "announcement_removal",
            "withdraw",
            "unpublish_announcement",
            "announcement_unpublish",
            "announcement:deleted"
        )) {
            assertEquals(
                type, "deleted",
                fcmRetractKind(mapOf("type" to type))
            )
        }
        assertEquals(
            "paused",
            fcmRetractKind(
                mapOf("type" to "announcement:paused")
            )
        )
        // Legit twins never retract.
        assertNull(
            fcmRetractKind(mapOf("type" to "announcement"))
        )
        assertNull(
            fcmRetractKind(mapOf("action" to "link"))
        )
        for (type in listOf(
            "request_sync", "force_sync",
            "sync-request"
        )) {
            assertTrue(
                type,
                fcmSyncRequested(mapOf("type" to type))
            )
        }
        assertTrue(
            fcmSyncRequested(
                mapOf("request_sync" to "true")
            )
        )
        assertTrue(
            fcmSyncRequested(
                mapOf("force_sync" to "yes")
            )
        )
        assertFalse(
            fcmSyncRequested(
                mapOf("force_sync" to "no")
            )
        )
    }
}
