package com.example

import android.content.Context
import androidx.compose.ui.text.LinkAnnotation
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementFrequencyStore
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementParser
import com.example.announcements.OrderedIdListStore
import com.example.announcements.fcmPauseVersionMillis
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
import java.time.Instant
import java.time.ZoneId

// Round 54 Area C regression tests (written, not
// run here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound54Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val now = System.currentTimeMillis()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(
            context, AppDatabase::class.java
        ).allowMainThreadQueries().build()
        listOf(
            "one_crore_announcement_history_prefs",
            "one_crore_announcements_prefs"
        ).forEach { name ->
            context.getSharedPreferences(
                name, Context.MODE_PRIVATE
            ).edit().clear().commit()
        }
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

    private fun inScript(value: Long, zero: Char): String =
        value.toString().map { c ->
            if (c.isDigit()) zero + (c - '0') else c
        }.joinToString("")

    // F1 (P2): se-le-kar spellings — digit and
    // ordinal ranges, import preserves.
    @Test
    fun volumeSeLeKarVariants() {
        for (raw in listOf(
            "jild 3 se leke 5 tak",
            "جلد 3 سے لیکر 5 تک",
            "jild 3 se le kr 5 tak",
            "jild 3 se lay kar 5 tak",
            "جلد 3 سے لے کے 5 تک",
            "3 se leke 5"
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
            "hissa awwal se leke soum tak",
            "awwal se leke soum tak hissa",
            "حصہ اول سے لیکر سوم تک",
            "اول سے لیکر سوم تک حصہ",
            "hissa awwal se le kr soum tak",
            "awwal se le kr soum tak hissa",
            "hissa awwal se lay kar soum tak",
            "awwal se lay kar soum tak hissa",
            "حصہ اول سے لے کے سوم تک",
            "اول سے لے کے سوم تک حصہ"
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
                    title = "Bahar jild 3 se leke 5 tak"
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
                        "se lay kar soum tak"
                )
            )
        )
        // Guard: no digit after the phrase.
        assertEquals(
            3,
            books().requestedVolume(
                "jild 3 se leke aaya"
            )
        )
    }

    // F2 (P2): larke / banaat / talibeen /
    // ladkiyaan / donoon — canonical + DAO +
    // query together.
    @Test
    fun audienceVariants() = runBlocking {
        for (raw in listOf(
            "donoon ke liye", "donoon",
            "دونو کے لیے", "دونو"
        )) {
            assertEquals(
                raw, "students",
                LocalDataSync
                    .canonicalImportAudience(raw)
            )
            assertNull(raw, books().parseAudience(raw))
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
        }
        for ((raw, expected) in listOf(
            "larke ke liye" to "boys",
            "talibeen" to "boys",
            "banaat" to "girls",
            "ladkiyaan" to "girls",
            "larkiyaan ke liye" to "girls"
        )) {
            assertEquals(
                raw, expected,
                books().parseAudience(raw)
            )
            assertEquals(
                raw, expected,
                LocalDataSync
                    .canonicalImportAudience(raw)
            )
        }
        // Content guard.
        assertEquals(
            "donoon jild",
            LocalDataSync.canonicalImportAudience(
                "donoon jild"
            )
        )
        db.localBookDao().insertAll(
            listOf(
                "donoon ke liye", "دونو کے لیے",
                "larke ke liye", "talibeen",
                "banaat", "ladkiyaan"
            ).mapIndexed { i, audience ->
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
        assertTrue(
            girlsFetched.containsAll(
                setOf("aud_0", "aud_1", "aud_4", "aud_5")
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
                setOf("aud_0", "aud_1", "aud_2", "aud_3")
            )
        )
    }

    // F3: medium-of-instruction prefixes.
    @Test
    fun languageMediumPrefixes() {
        for ((raw, expected) in listOf(
            "ذریعہ تعلیم اردو" to "ur",
            "لغة التعليم العربية" to "ar",
            "teaching language urdu" to "ur",
            "teaching language roman urdu" to "ur",
            "language medium urdu" to "ur",
            "language medium roman urdu" to "ur"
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
                "teaching language urdu class"
            )
        )
        assertNull(
            canonicalConfigLanguage(
                "language medium urdu class"
            )
        )
        assertNull(
            canonicalConfigLanguage(
                "ذریعہ تعلیم اردو کلاس"
            )
        )
    }

    // F4 (P2): bare stamp starts — Nd-led
    // scalar/array fresh like the parser;
    // ＋now / .now whole-token 0.
    // F5: org.json whitespace c <= ' '.
    @Test
    fun scannerBareStartsAndWhitespace() {
        fun fieldStamp(raw: String): Long? =
            OrderedIdListStore
                .boundedJsonFieldStampMax(
                    raw, setOf("lastShownAtMillis"),
                    fieldDepth = 1,
                    maxScanChars = raw.length
                )["lastShownAtMillis"]
        fun arrayStamp(raw: String): Long? =
            OrderedIdListStore
                .boundedJsonFieldStampMax(
                    raw, setOf("timestamps"),
                    fieldDepth = 1,
                    maxScanChars = raw.length,
                    arrayStampFields =
                        setOf("timestamps")
                )["timestamps"]
        val ndNow = inScript(now, '०')
        // Scalar Nd-led field + history cheap.
        assertEquals(
            now,
            fieldStamp(
                "{\"lastShownAtMillis\":$ndNow}"
            )
        )
        assertEquals(
            now,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    historyRaw(ndNow), now
                )
        )
        // Array Nd-led element.
        assertEquals(
            now,
            arrayStamp("{\"timestamps\":[$ndNow]}")
        )
        // Array ＋now / .now judge whole: 0.
        assertEquals(
            0L,
            arrayStamp(
                "{\"timestamps\":[＋$now]}"
            )
        )
        assertEquals(
            0L,
            arrayStamp("{\"timestamps\":[.$now]}")
        )
        assertEquals(
            0L,
            fieldStamp(
                "{\"lastShownAtMillis\":＋$now}"
            )
        )
        assertEquals(
            0L,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    historyRaw("＋$now"), now
                )
        )
        // Legit twins stay fresh.
        assertEquals(
            now,
            arrayStamp("{\"timestamps\":[$now]}")
        )
        assertEquals(
            now,
            fieldStamp(
                "{\"lastShownAtMillis\":$now}"
            )
        )
        // F5: VT / BS / BEL between tokens.
        for (ws in listOf("\u000B", "\u0008", "\u0007")) {
            assertEquals(
                ws.codePointAt(0).toString(), now,
                fieldStamp(
                    "{\"lastShownAtMillis\"$ws:$ws$now}"
                )
            )
            assertEquals(
                now,
                AnnouncementHistoryStore
                    .cheapHistorySlotRecency(
                        historyRaw("$ws$now"), now
                    )
            )
            assertTrue(
                LocalDataSync.jsonDepthAcceptable(
                    "{$ws\"a\"$ws:$ws\"[[[\"}"
                )
            )
        }
        // Literal delimiters parity: a VT ends
        // the literal, then skips as whitespace.
        assertEquals(
            now,
            fieldStamp(
                "{lastShownAtMillis\u000B:$now}"
            )
        )
        assertEquals(
            now,
            fieldStamp(
                "{\"lastShownAtMillis\":$now\u000B}"
            )
        )
        // Gemini span scan: VT before a quote.
        assertEquals(
            listOf("item_1]"),
            GeminiBookSuggest.parseTitles(
                "[\u000B\"item_1]\"]"
            )
        )
    }

    // F7: small separators + ⦃⦄/❪❫ brackets.
    // F11: hawala label variants.
    @Test
    fun hawalaSmallFormsAndLabels() {
        for (sep in listOf(
            "\uFE51", "\uFE58", "\uFE5F", "\uFE60",
            "\uFE61", "\uFE62", "\uFE66", "\uFE68",
            "\uFE6A", "\uFE6B"
        )) {
            assertEquals(
                sep, "کتاب",
                LocalDataSync.boundedHawalaReference(
                    "حوالہ${sep}کتاب"
                )
            )
        }
        for (raw in listOf(
            "⦃حوالہ: کتاب⦄",
            "❪حوالہ: کتاب❫",
            // F11
            "حوالہ جات نمبر: کتاب",
            "حوالہ جات نمبر کتاب",
            "Reference number: کتاب",
            "Ref no: کتاب",
            "Ref no. کتاب",
            "المرجع رقم: کتاب",
            "Source: کتاب",
            "hawala: کتاب",
            "hawala number: کتاب"
        )) {
            assertEquals(
                raw, "کتاب",
                LocalDataSync.boundedHawalaReference(raw)
            )
        }
        // Suffixed labels strip colon-less.
        assertEquals(
            "book is here",
            LocalDataSync.boundedHawalaReference("Reference number book is here")
        )
        assertEquals("X", LocalDataSync.boundedHawalaReference("Ref no X"))
        assertEquals(
            "٥", LocalDataSync.boundedHawalaReference("المرجع رقم ٥")
        )
        assertEquals(
            "X", LocalDataSync.boundedHawalaReference("hawala number X")
        )
        // Content guards.
        for (raw in listOf(
            "حوالہ جات نمبر کی کتاب",
            "Source book is here",
            "hawala kitab hai"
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
                        "Bahar part ⦃first and second⦄"
                )
            )
        )
    }

    // F8: volume dot variants; spaced sign.
    @Test
    fun volumeDotsAndSpacedSign() {
        for (raw in listOf(
            "جلد 2\uFE52" + "5",
            "جلد 2\uFF61" + "5",
            "جلد 2\u30FB" + "5"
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
            2,
            boundedBookVolumeNumber("جلد 2\uFE52" + "0")
        )
        // Spaced minus signs everywhere.
        assertNull(books().requestedVolume("bahar - 2"))
        assertNull(books().requestedVolume("bahar -2"))
        assertNull(books().requestedVolume("- 2 jild"))
        assertNull(books().requestedVolume("-2 jild"))
        assertNull(
            books().requestedVolume("bahar jild - 2")
        )
        assertNull(boundedBookVolumeNumber("جلد - 2"))
        assertNull(
            books().volumeNumber(
                BookEntry(title = "Bahar - 2 jild")
            )
        )
        // Legit twins: glued separator, plain.
        assertEquals(
            2, books().requestedVolume("bahar jild-2")
        )
        assertEquals(
            2, books().requestedVolume("bahar 2")
        )
        assertEquals(
            2, books().requestedVolume("2 jild")
        )
        assertEquals(
            2, boundedBookVolumeNumber("جلد-2")
        )
    }

    // F9: Cc/DEL and Co stop linkify;
    // validator rejects Co.
    @Test
    fun ccCoLinkify() {
        for (mark in listOf(
            "\u0007", "\u0008", "\u007F", "\u0085",
            "\uE000"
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
        // Supplementary private use too.
        val supplementaryCo =
            String(Character.toChars(0xF0000))
        assertEquals(
            listOf("https://example.com/a"),
            linkUrls(
                "see https://example.com/a" +
                    supplementaryCo + "b end"
            )
        )
        assertFalse(
            isValidHttpUrlWithHost(
                "https://example.com/a" +
                    supplementaryCo + "b"
            )
        )
        // Legit twin links whole.
        assertEquals(
            listOf("https://example.com/ab"),
            linkUrls("see https://example.com/ab end")
        )
    }

    // F10: numeric saal + feminine saal.
    @Test
    fun darjaSaalNumericFeminine() {
        for ((raw, expected) in listOf(
            "saal 3" to "خاصہ اول",
            "3rd saal" to "خاصہ اول",
            "saal-3" to "خاصہ اول",
            "سال ۳" to "خاصہ اول",
            "pehli saal" to "عامہ اول",
            "پہلی سال" to "عامہ اول",
            "teesri saal" to "خاصہ اول",
            "chauthi saal" to "خاصہ دوم",
            "panchvi saal" to "عالیہ اول",
            "chhati saal" to "عالیہ دوم",
            "satvi saal" to "عالمیہ اول",
            "aathvi saal" to "عالمیہ دوم"
        )) {
            assertEquals(
                raw, expected, books().parseDarja(raw)
            )
        }
        // Token words: the feminine ordinal and
        // saal leave the book tokens.
        assertTrue(
            books().parseSmartFilters(
                "pehli saal ki kitab", null
            ).bookTokens.none {
                it in setOf("pehli", "saal")
            }
        )
        assertTrue(
            books().parseSmartFilters(
                "پہلی سال کی کتاب", null
            ).bookTokens.none {
                it in setOf("پہلی", "سال")
            }
        )
        // Guards.
        assertNull(books().parseDarja("saal"))
        assertNull(books().parseDarja("pehli"))
        assertNull(books().parseDarja("saal 9"))
    }

    // F12: caps Nd/fullwidth/٫ strings,
    // audience cache exact-integral,
    // exponent mega fractional saturation.
    @Test
    fun capsExactAndAudienceCache() {
        fun cap(raw: Any?): Int =
            AnnouncementParser.parseBoundedInt(
                raw, minVal = 1, maxVal = 10,
                defaultVal = 3
            )
        assertEquals(2, cap("۲"))
        assertEquals(2, cap("２"))
        assertEquals(2, cap("2٫0"))
        assertEquals(2, cap("２．０"))
        assertEquals(2, cap("＋２"))
        assertEquals(3, cap("۲٫۵"))
        assertEquals(2, cap("2ｅ0"))
        // Exact cancellation still reads.
        assertEquals(
            1, cap("1" + "0".repeat(100) + "e-100")
        )
        // Mega exponent over a mega trailing-
        // zero mantissa is fractional, never
        // the capped-exponent integral.
        assertEquals(
            3,
            cap(
                "1" + "0".repeat(1_000_000) +
                    "e-100000000"
            )
        )
        // Audience cache: fractional floors no
        // longer; integral twins read.
        val todayKey = Instant.ofEpochMilli(now)
            .atZone(ZoneId.systemDefault())
            .toLocalDate().toString()
        fun writeCache(today: String, target: String) {
            context.getSharedPreferences(
                "one_crore_announcements_prefs",
                Context.MODE_PRIVATE
            ).edit().putString(
                "ann_audience_ctx_u1",
                "{\"todayCount\":$today," +
                    "\"dailyTarget\":$target," +
                    "\"lastActiveAtMillis\":$now," +
                    "\"cachedAtMillis\":$now," +
                    "\"cachedDateKey\":\"$todayKey\"}"
            ).commit()
        }
        writeCache("2.9", "2600.9")
        var read = AnnouncementFrequencyStore
            .readCachedAudienceContext(context, "u1", now)
        assertEquals(0L, read?.todayCount)
        assertEquals(2600, read?.dailyTarget)
        writeCache("2.0", "\"2600\"")
        read = AnnouncementFrequencyStore
            .readCachedAudienceContext(context, "u1", now)
        assertEquals(2L, read?.todayCount)
        assertEquals(2600, read?.dailyTarget)
    }

    // F13: createdAt first-valid alias,
    // fractional Number, timestampValue,
    // {seconds, nanos}.
    @Test
    fun createdAtFirstValid() {
        val seconds = 1_767_225_600L
        val millis = seconds * 1000L
        fun created(json: String): Long =
            LocalDataSync.parseCreatedAtMillis(
                JSONObject(json)
            )
        // Garbage / 0 / out-window primary
        // does not shadow the real alias.
        for (primary in listOf(
            "\"garbage\"", "0", "1", "\"0\""
        )) {
            assertEquals(
                primary, millis,
                created(
                    "{\"createdAtMillis\":$primary," +
                        "\"createdAt\":$millis}"
                )
            )
        }
        // Fractional Number rejects like the
        // string twin; the alias then wins.
        assertEquals(
            0L,
            created(
                "{\"createdAt\":${millis}.5}"
            )
        )
        assertEquals(
            millis,
            created(
                "{\"createdAtMillis\":${millis}.5," +
                    "\"createdAt\":$millis}"
            )
        )
        // timestampValue wrapper, both shapes.
        assertEquals(
            millis,
            created(
                "{\"createdAt\":{\"timestampValue\":" +
                    "\"2026-01-01T00:00:00Z\"}}"
            )
        )
        assertEquals(
            millis,
            created(
                "{\"createdAt\":{\"timestampValue\":" +
                    "{\"seconds\":$seconds}}}"
            )
        )
        // {seconds, nanos}.
        assertEquals(
            millis + 500L,
            created(
                "{\"createdAt\":{\"seconds\":" +
                    "$seconds,\"nanos\":500000000}}"
            )
        )
        // Seconds first-valid too.
        assertEquals(
            millis,
            created(
                "{\"createdAt\":{\"seconds\":0," +
                    "\"_seconds\":$seconds}}"
            )
        )
        assertEquals(
            millis,
            created(
                "{\"createdAt\":{\"seconds\":" +
                    "\"garbage\",\"_seconds\":$seconds}}"
            )
        )
        // Legit primary still wins.
        assertEquals(
            millis,
            created(
                "{\"createdAtMillis\":$millis," +
                    "\"createdAt\":$seconds}"
            )
        )
    }

    // F14: Gemini single-quoted array
    // preference; empty terms object skips.
    @Test
    fun geminiPreference() {
        assertEquals(
            listOf("item_1"),
            GeminiBookSuggest.parseTitles(
                "note [see] ['item_1']"
            )
        )
        assertEquals(
            listOf("see"),
            GeminiBookSuggest.parseTitles("[see]")
        )
        assertEquals(
            listOf("wuzu"),
            GeminiBookSuggest.parseUnderstood(
                "{\"terms\":[],\"ids\":[]} " +
                    "{\"terms\":[\"wuzu\"]," +
                    "\"ids\":[\"item_1\"]}",
                setOf("item_1")
            ).terms
        )
        assertEquals(
            listOf("item_1"),
            GeminiBookSuggest.parseUnderstood(
                "{\"terms\":[],\"ids\":[]} " +
                    "{\"terms\":[\"wuzu\"]," +
                    "\"ids\":[\"item_1\"]}",
                setOf("item_1")
            ).ids
        )
        // Empty-only reply still reads empty.
        assertTrue(
            GeminiBookSuggest.parseUnderstood(
                "{\"terms\":[],\"ids\":[]}",
                setOf("item_1")
            ).terms.isEmpty()
        )
    }

    // F15: FCM retract/sync/pause aliases.
    @Test
    fun fcmForms() {
        for (type in listOf(
            "paused_announcement",
            "pausedAnnouncement",
            "announcement.paused"
        )) {
            assertEquals(
                type, "paused",
                fcmRetractKind(mapOf("type" to type))
            )
        }
        for (type in listOf(
            "remove", "announcement_remove",
            "unpublish", "withdrawn",
            "announcement_withdrawn",
            "retract_announcement",
            "announcementDeleted",
            "announcement.deleted",
            "removeAnnouncement"
        )) {
            assertEquals(
                type, "deleted",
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
        assertTrue(
            fcmSyncRequested(mapOf("sync_now" to "true"))
        )
        assertTrue(
            fcmSyncRequested(
                mapOf("sync_requested" to "yes")
            )
        )
        assertTrue(
            fcmSyncRequested(mapOf("type" to "sync_now"))
        )
        assertFalse(
            fcmSyncRequested(mapOf("sync_now" to "no"))
        )
        assertEquals(
            now,
            fcmPauseVersionMillis(
                mapOf("paused_at" to now.toString())
            )
        )
        assertEquals(
            now,
            fcmPauseVersionMillis(
                mapOf("pause_version" to now.toString())
            )
        )
    }
}
