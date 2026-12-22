package com.example

import android.content.Context
import androidx.compose.ui.text.LinkAnnotation
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementParser
import com.example.announcements.OrderedIdListStore
import com.example.announcements.isValidHttpUrlWithHost
import com.example.announcements.stripUrlFormatControls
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
import com.example.qa.parseConfigLanguages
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

// Round 53 Area C regression tests (written, not
// run here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound53Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val now = System.currentTimeMillis()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(
            context, AppDatabase::class.java
        ).allowMainThreadQueries().build()
        context.getSharedPreferences(
            "one_crore_announcement_history_prefs",
            Context.MODE_PRIVATE
        ).edit().clear().commit()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun books() = BookRepository(context, db)

    private fun historyRaw(recordedAt: String): String =
        "[{\"announcement\":{\"id\":\"fresh1\"," +
            "\"title\":\"T\",\"body\":\"B\"}," +
            "\"recordedAtMillis\":$recordedAt}]"

    private fun linkUrls(body: String): List<String> {
        val linkified = buildLinkifiedAnnouncementBody(body)
        return linkified.getLinkAnnotations(0, linkified.length)
            .map { (it.item as LinkAnnotation.Url).url }
    }

    // F1 (P2): se le kar range — field/title/
    // query/normalize/dedup, ordinal parity,
    // import never destroys the range.
    @Test
    fun volumeSeLeKarRange() {
        for (raw in listOf(
            "jild 3 se le kar 5 tak",
            "جلد 3 سے لے کر 5 تک",
            "jild 3 le kar 5",
            "jild 3 se lekar 5 tak",
            "3 se le kar 5 tak"
        )) {
            assertEquals(
                raw, setOf(3, 4, 5),
                combinedBookVolumeNumbers(raw)
            )
            assertNull(raw, boundedBookVolumeNumber(raw))
            // Import keeps the original text.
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
        // Ordinal parity, both orders.
        assertEquals(
            setOf(1, 2, 3),
            ordinalPairBookVolumeNumbers(
                "hissa awwal se le kar soum tak"
            )
        )
        assertEquals(
            setOf(1, 2, 3),
            ordinalPairBookVolumeNumbers(
                "awwal se le kar soum tak hissa"
            )
        )
        assertEquals(
            setOf(1, 2, 3),
            ordinalPairBookVolumeNumbers(
                "حصہ اول سے لے کر سوم تک"
            )
        )
        // Dedup twins meet.
        assertEquals(
            books().bookDedupKey(
                BookEntry(title = "Bahar jild 3-5")
            ),
            books().bookDedupKey(
                BookEntry(
                    title =
                        "Bahar jild 3 se le kar 5 tak"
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
                        "se le kar soum tak"
                )
            )
        )
        // Guard: no digit after kar, no range.
        assertEquals(
            3,
            books().requestedVolume(
                "jild 3 se le kar aaya"
            )
        )
    }

    // F2 (P2): dono ke liye / donon / دونوں
    // کے لیے, banat/baneen Roman, ladko/
    // ladkiyo oblique — canonical + matches
    // + DAO + query parse together.
    @Test
    fun audienceDonoBanatOblique() = runBlocking {
        val bothForms = listOf(
            "dono ke liye", "donon ke liye",
            "dono", "donon", "دونوں کے لیے"
        )
        for (raw in bothForms) {
            assertEquals(
                raw, "students",
                LocalDataSync
                    .canonicalImportAudience(raw)
            )
            for (aud in listOf("boys", "girls")) {
                assertTrue(
                    "$raw/$aud",
                    books().matchesFilters(
                        BookEntry(
                            id = "b", title = "کتاب",
                            type = "book",
                            audience = raw
                        ),
                        BookRepository.SmartFilters(
                            audience = aud
                        )
                    )
                )
            }
            // Query: both = no restriction.
            assertNull(raw, books().parseAudience(raw))
        }
        assertEquals(
            "girls", books().parseAudience("banat")
        )
        assertEquals(
            "boys", books().parseAudience("baneen")
        )
        assertEquals(
            "boys",
            books().parseAudience("ladko ke liye")
        )
        assertEquals(
            "girls",
            books().parseAudience("ladkiyo ke liye")
        )
        assertEquals(
            "girls",
            LocalDataSync.canonicalImportAudience(
                "banat"
            )
        )
        assertEquals(
            "boys",
            LocalDataSync.canonicalImportAudience(
                "baneen"
            )
        )
        // Content guard.
        assertEquals(
            "dono jild",
            LocalDataSync.canonicalImportAudience(
                "dono jild"
            )
        )
        db.localBookDao().insertAll(
            bothForms.mapIndexed { i, audience ->
                LocalBookEntity(
                    id = "both_$i", title = "کتاب",
                    darja = "خاصہ اول",
                    audience = audience
                )
            } + listOf(
                LocalBookEntity(
                    id = "banat_row", title = "کتاب",
                    darja = "خاصہ اول",
                    audience = "banat"
                ),
                LocalBookEntity(
                    id = "ladkiyo_row", title = "کتاب",
                    darja = "خاصہ اول",
                    audience = "ladkiyo ke liye"
                ),
                LocalBookEntity(
                    id = "baneen_row", title = "کتاب",
                    darja = "خاصہ اول",
                    audience = "baneen"
                ),
                LocalBookEntity(
                    id = "ladko_row", title = "کتاب",
                    darja = "خاصہ اول",
                    audience = "ladko ke liye"
                )
            )
        )
        val bothIds = bothForms.indices
            .map { "both_$it" }.toSet()
        val girlsFetched = db.localBookDao()
            .searchAudienceDarja(
                buildAudienceDarjaQuery(
                    "خاصہ اول", null, "girls",
                    BookRepository.GIRLS_AUDIENCE_WORDS,
                    50
                )
            ).map { it.id }.toSet()
        assertTrue(
            girlsFetched.containsAll(
                bothIds + setOf(
                    "banat_row", "ladkiyo_row"
                )
            )
        )
        val boysFetched = db.localBookDao()
            .searchAudienceDarja(
                buildAudienceDarjaQuery(
                    "خاصہ اول", null, "boys",
                    BookRepository.BOYS_AUDIENCE_WORDS,
                    50
                )
            ).map { it.id }.toSet()
        assertTrue(
            boysFetched.containsAll(
                bothIds + setOf(
                    "baneen_row", "ladko_row"
                )
            )
        )
    }

    // F3: bare عربية, language of
    // instruction, medium language,
    // romanised urdu.
    @Test
    fun languageBareArabiaAndPrefixes() {
        for ((raw, expected) in listOf(
            "عربية" to "ar",
            "language of instruction urdu" to "ur",
            "language of instruction english" to "en",
            "language of instruction roman urdu"
                to "ur",
            "medium language urdu" to "ur",
            "medium language roman urdu" to "ur",
            "romanised urdu" to "ur",
            "romanized urdu" to "ur",
            "medium romanised urdu" to "ur"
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
        assertEquals(
            listOf("ur"),
            parseConfigLanguages(
                mapOf(
                    "languages" to
                        listOf("romanised urdu")
                )
            )
        )
        // Guards: content after the language,
        // romanised alone names nothing.
        assertNull(
            canonicalConfigLanguage(
                "language of instruction urdu class"
            )
        )
        assertNull(
            canonicalConfigLanguage(
                "medium language urdu class"
            )
        )
        assertNull(canonicalConfigLanguage("romanised"))
    }

    // F4 (P2): a plus stamp is 0 on every
    // path — cheap, field, parser, quoted.
    // F5: FF whitespace, CR comment ends.
    // F6: field-scan trailing letters judge
    // whole. F7: overflow saturates.
    @Test
    fun scannerPlusFfCrTrailingOverflow() {
        // F4: bare and quoted plus.
        assertEquals(
            0L,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    historyRaw("+$now"), now
                )
        )
        assertEquals(
            0L,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    historyRaw("\"+$now\""), now
                )
        )
        assertNull(
            OrderedIdListStore
                .parseBoundedStampText("+$now")
        )
        assertEquals(
            0L,
            AnnouncementParser.parseTimestampMillis(
                "+$now", 0L
            )
        )
        // Cluster B reclassify (proof): Android
        // org.json JSONTokener.readLiteral tries
        // Long.parseLong on the bare literal, so
        // +<now> is already a Long inside the
        // JSONObject — indistinguishable from a
        // plain <now> at recordedAtMillisValue.
        // Plus rejection holds on every path
        // that still sees raw text (cheap slot,
        // field scan, parser string, quoted
        // twin below); it cannot be judged
        // after the JSONObject parse.
        assertEquals(
            now,
            AnnouncementHistoryStore
                .recordedAtMillisValue(
                    JSONObject(
                        "{\"recordedAtMillis\":+$now}"
                    )
                )
        )
        assertEquals(
            0L,
            AnnouncementHistoryStore
                .recordedAtMillisValue(
                    JSONObject(
                        "{\"recordedAtMillis\":" +
                            "\"+$now\"}"
                    )
                )
        )
        fun fieldStamp(raw: String): Long? =
            OrderedIdListStore
                .boundedJsonFieldStampMax(
                    raw, setOf("lastShownAtMillis"),
                    fieldDepth = 1,
                    maxScanChars = raw.length
                )["lastShownAtMillis"]
        assertEquals(
            0L,
            fieldStamp(
                "{\"lastShownAtMillis\":+$now}"
            )
        )
        assertEquals(
            0L,
            fieldStamp(
                "{\"lastShownAtMillis\":\"+$now\"}"
            )
        )
        // Legit twins: plain stamp fresh,
        // exponent plus is a real number.
        assertEquals(
            now,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    historyRaw("$now"), now
                )
        )
        assertEquals(
            100_000L,
            OrderedIdListStore
                .parseBoundedStampText("1e+5")
        )
        // F5: FF between tokens, CR ends a
        // // and a # comment.
        assertEquals(
            now,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    historyRaw("\u000C$now"), now
                )
        )
        val entry = historyRaw("$now")
            .removeSurrounding("[", "]")
        assertEquals(
            now,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    "[//c\r$entry]", now
                )
        )
        assertEquals(
            now,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    "[#c\r$entry]", now
                )
        )
        assertEquals(
            now,
            fieldStamp(
                "{\"lastShownAtMillis\":\u000C$now}"
            )
        )
        assertEquals(
            now,
            fieldStamp(
                "{\"lastShownAtMillis\"//c\r:$now}"
            )
        )
        assertTrue(
            LocalDataSync.jsonDepthAcceptable(
                "// [[[\r{}"
            )
        )
        assertTrue(
            LocalDataSync.jsonDepthAcceptable(
                "# [[[\r{}"
            )
        )
        assertTrue(
            LocalDataSync.jsonDepthAcceptable(
                "\u000C{}"
            )
        )
        assertFalse(
            LocalDataSync.jsonDepthAcceptable(
                "\u000C" + "[".repeat(200)
            )
        )
        // F6: trailing letters judge whole.
        for (raw in listOf(
            "${now}abc", "0x10g", "010a", "1e5x"
        )) {
            assertEquals(
                raw, 0L,
                fieldStamp(
                    "{\"lastShownAtMillis\":$raw}"
                )
            )
        }
        assertEquals(
            now,
            fieldStamp(
                "{\"lastShownAtMillis\":$now}"
            )
        )
        assertEquals(
            16L,
            fieldStamp(
                "{\"lastShownAtMillis\":0x10}"
            )
        )
        assertEquals(
            8L,
            fieldStamp(
                "{\"lastShownAtMillis\":010}"
            )
        )
        // F7: overflow saturates to MAX,
        // bounded to now — no 32-digit cliff.
        assertEquals(
            Long.MAX_VALUE,
            OrderedIdListStore
                .parseBoundedStampText("1e400")
        )
        assertEquals(
            Long.MIN_VALUE,
            OrderedIdListStore
                .parseBoundedStampText("-1e400")
        )
        assertEquals(
            Long.MAX_VALUE,
            OrderedIdListStore
                .parseBoundedStampText(
                    "1" + "0".repeat(32)
                )
        )
        assertEquals(
            0L,
            OrderedIdListStore
                .parseBoundedStampText("1e-400")
        )
        assertEquals(
            now,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    historyRaw("1e400"), now
                )
        )
        assertEquals(
            now,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    historyRaw("1" + "0".repeat(32)),
                    now
                )
        )
    }

    // F8: small brackets + separators in
    // the shared tables. F12: حوالہ نمبر
    // and Reference:/Ref:/المرجع: labels.
    @Test
    fun hawalaSmallBracketsAndLabels() {
        for (raw in listOf(
            "\uFE59حوالہ: کتاب\uFE5A",
            "\uFE5Bحوالہ: کتاب\uFE5C",
            "\uFE5Dحوالہ: کتاب\uFE5E",
            "⦅حوالہ: کتاب⦆",
            "❨حوالہ: کتاب❩",
            "⟬حوالہ: کتاب⟭",
            "حوالہ\uFE50کتاب",
            "حوالہ\uFE54کتاب",
            "حوالہ\uFE56کتاب",
            "حوالہ\uFE57کتاب",
            // F12
            "حوالہ نمبر: کتاب",
            "حوالہ نمبر کتاب",
            "Reference: کتاب",
            "reference: کتاب",
            // Round 58: plural References:
            // strips like the singular.
            "References: کتاب",
            "Ref: کتاب",
            "المرجع: کتاب",
            "Reference: حوالہ: کتاب"
        )) {
            assertEquals(
                raw, "کتاب",
                LocalDataSync
                    .boundedHawalaReference(raw)
            )
        }
        // Content guards.
        for (raw in listOf(
            "حوالہ نمبر کی کتاب",
            "Reference book is here"
        )) {
            assertEquals(
                raw, raw,
                LocalDataSync
                    .boundedHawalaReference(raw)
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
                        "Bahar part ⦅first and second⦆"
                )
            )
        )
    }

    // F9: No/Nl cap 1000, decimal dot
    // variants, superscript minus.
    @Test
    fun volumeCap1000DotsSuperscriptMinus() {
        assertEquals(
            1000, boundedBookVolumeNumber("جلد ↀ")
        )
        assertEquals(
            1000, boundedBookVolumeNumber("jild 1000")
        )
        assertNull(boundedBookVolumeNumber("jild 1001"))
        for (raw in listOf(
            "جلد 2․5", "جلد 2。5", "جلد 2·5"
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
        // Integral dot variant is that volume.
        assertEquals(
            2, boundedBookVolumeNumber("جلد 2․0")
        )
        // Superscript minus: no volume,
        // parity with the ASCII sign; the
        // glued hyphen stays a separator.
        assertNull(boundedBookVolumeNumber("جلد ⁻2"))
        assertNull(boundedBookVolumeNumber("⁻2"))
        assertNull(boundedBookVolumeNumber("⁻2 جلد"))
        assertNull(
            books().requestedVolume("bahar jild ⁻2")
        )
        assertNull(
            books().requestedVolume("bahar ⁻2 jild")
        )
        assertEquals(
            2, books().requestedVolume("bahar jild-2")
        )
        assertEquals(
            2, boundedBookVolumeNumber("جلد-2")
        )
    }

    // F10: Cn stops linkify like the tag
    // plane; lone surrogate Cs rejected.
    @Test
    fun cnCsLinkifyConsistency() {
        // Non-tag Cn (U+0378): prefix links.
        assertEquals(
            listOf("https://example.com/a"),
            linkUrls(
                "see https://example.com/a\u0378b end"
            )
        )
        // Lone surrogate: prefix links.
        assertEquals(
            listOf("https://example.com/a"),
            linkUrls(
                "see https://example.com/a\uD800b end"
            )
        )
        assertFalse(
            isValidHttpUrlWithHost(
                "https://example.com/a\u0378b"
            )
        )
        assertFalse(
            isValidHttpUrlWithHost(
                "https://example.com/a\uD800b"
            )
        )
        // Labels strip the lone surrogate.
        assertEquals(
            "ab",
            stripUrlFormatControls("a\uD800b")
        )
        // Legit twin links whole.
        assertEquals(
            listOf("https://example.com/ab"),
            linkUrls("see https://example.com/ab end")
        )
    }

    // F11: darja Roman saal forms.
    @Test
    fun darjaRomanSaal() {
        for ((raw, expected) in listOf(
            "pehla saal" to "عامہ اول",
            "pehle saal ki kitab" to "عامہ اول",
            "saal awwal" to "عامہ اول",
            "dusra saal" to "عامہ دوم",
            "dusre saal" to "عامہ دوم",
            "saal doum" to "عامہ دوم",
            "teesra saal" to "خاصہ اول",
            "saal soum" to "خاصہ اول",
            "chautha saal" to "خاصہ دوم",
            "panchwa saal" to "عالیہ اول",
            "panchwe saal" to "عالیہ اول",
            "chhata saal" to "عالیہ دوم",
            "satwa saal" to "عالمیہ اول",
            "aathwa saal" to "عالمیہ دوم",
            "saal hashtum" to "عالمیہ دوم"
        )) {
            assertEquals(
                raw, expected, books().parseDarja(raw)
            )
        }
        // Urdu twins unchanged; a bare
        // ordinal names no darja.
        assertEquals(
            "عامہ اول", books().parseDarja("پہلا سال")
        )
        assertEquals(
            "عامہ اول", books().parseDarja("سال اول")
        )
        assertNull(books().parseDarja("pehla"))
        assertNull(books().parseDarja("saal"))
    }

    // F13: caps exact-integral; +000...2
    // past 32 chars judges like its twin.
    @Test
    fun capsExactIntegral() {
        fun cap(raw: Any?): Int =
            AnnouncementParser.parseBoundedInt(
                raw, minVal = 1, maxVal = 10,
                defaultVal = 3
            )
        assertEquals(3, cap(2.9))
        assertEquals(3, cap("2.9"))
        assertEquals(2, cap(2.0))
        assertEquals(2, cap("2.0"))
        assertEquals(2, cap("2e0"))
        assertEquals(2, cap(2))
        assertEquals(
            2, cap("+" + "0".repeat(40) + "2")
        )
        assertEquals(
            2, cap("0".repeat(40) + "2")
        )
        assertEquals(10, cap("99999999999999999999"))
        assertEquals(3, cap("2.5e0"))
        assertEquals(20.coerceAtMost(10), cap("2e1"))
    }

    // F14: import createdAt shapes.
    @Test
    fun importCreatedAtShapes() {
        val seconds = 1_767_225_600L
        val millis = seconds * 1000L
        fun created(json: String): Long =
            LocalDataSync.parseCreatedAtMillis(
                JSONObject(json)
            )
        assertEquals(
            millis,
            created(
                "{\"createdAt\":{\"_seconds\":" +
                    "$seconds,\"_nanoseconds\":0}}"
            )
        )
        assertEquals(
            millis + 500L,
            created(
                "{\"createdAt\":{\"_seconds\":" +
                    "$seconds," +
                    "\"_nanoseconds\":500000000}}"
            )
        )
        assertEquals(
            millis,
            created(
                "{\"createdAt\":{\"seconds\":" +
                    "$seconds}}"
            )
        )
        assertEquals(
            millis,
            created(
                "{\"createdAt\":" +
                    "\"2026-01-01T00:00:00Z\"}"
            )
        )
        assertEquals(
            millis,
            created("{\"createdAt\":\"$seconds\"}")
        )
        assertEquals(
            millis,
            created("{\"createdAt\":\"$millis\"}")
        )
        assertEquals(
            millis,
            created(
                "{\"createdAtMillis\":\"$millis\"}"
            )
        )
        // Bounded: garbage / out of window
        // is no date, order preserved for
        // the real forms above.
        assertEquals(
            0L, created("{\"createdAt\":\"garbage\"}")
        )
        assertEquals(
            0L,
            created(
                "{\"createdAt\":{\"_seconds\":1}}"
            )
        )
        assertEquals(0L, created("{}"))
    }

    // F15: Gemini prose before the real
    // array/object. F16: jsonDepth quote
    // after => opens a string.
    @Test
    fun geminiProseAndDepthQuote() {
        assertEquals(
            listOf("item_1"),
            GeminiBookSuggest.parseTitles(
                "note [see] [\"item_1\"]"
            )
        )
        assertEquals(
            listOf("item_1", "item_2"),
            GeminiBookSuggest.parseTitles(
                "[see] [\"item_1\", \"item_2\"]"
            )
        )
        // Unquoted-only reply still reads.
        assertEquals(
            listOf("see"),
            GeminiBookSuggest.parseTitles("[see]")
        )
        assertEquals(
            listOf("item_1"),
            GeminiBookSuggest.parseUnderstood(
                "note {see} {\"terms\":[]," +
                    "\"ids\":[\"item_1\"]}",
                setOf("item_1")
            ).ids
        )
        // F16
        assertTrue(
            LocalDataSync.jsonDepthAcceptable(
                "{\"a\"=>\"]]]\"}"
            )
        )
        assertTrue(
            LocalDataSync.jsonDepthAcceptable(
                "{\"a\"=>'" + "[".repeat(200) + "'}"
            )
        )
        assertFalse(
            LocalDataSync.jsonDepthAcceptable(
                "{\"a\"=>" + "[".repeat(200) + "}"
            )
        )
    }
}
