package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementParser
import com.example.data.local.AppDatabase
import com.example.data.local.LocalBookEntity
import com.example.data.local.boundedBookVolumeNumber
import com.example.data.local.buildAudienceDarjaQuery
import com.example.data.local.combinedBookVolumeNumbers
import com.example.data.local.isCombinedLikeBookVolume
import com.example.data.local.normalizeBookVolume
import com.example.data.local.stripArabicDiacritics
import com.example.data.local.titleCombinedBookVolumeNumbers
import com.example.data.local.unsafeCombinedBookVolumeKey
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.LocalDataSync
import com.example.qa.canonicalConfigLanguage
import com.example.qa.parseConfigLanguages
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

// Round 50 Area C regression tests (written, not
// run here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound50Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val now = System.currentTimeMillis()
    private val day = 24L * 60L * 60L * 1000L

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

    // F1 (P2): digit word ranges/lists parse in
    // field, title and query; normalize never
    // collapses a range to its first volume; a
    // legit "and"/"+" away from a volume word
    // (or with no digit after it) survives.
    @Test
    fun digitWordRangesAndLists() {
        for ((raw, expected) in listOf(
            "جلد 3 to 5" to setOf(3, 4, 5),
            "3 ta 5" to setOf(3, 4, 5),
            "3 se 5" to setOf(3, 4, 5),
            "3 سے 5" to setOf(3, 4, 5),
            "3 تا 5" to setOf(3, 4, 5),
            "3 TO 5" to setOf(3, 4, 5),
            "3 and 4" to setOf(3, 4),
            "3 and 5" to setOf(3, 5),
            "3 & 4" to setOf(3, 4),
            "3+4" to setOf(3, 4),
            "3 and 4 and 6" to setOf(3, 4, 6)
        )) {
            assertEquals(
                raw, expected,
                combinedBookVolumeNumbers(raw)
            )
            assertNull(raw, boundedBookVolumeNumber(raw))
            assertEquals(
                raw, raw, normalizeBookVolume(raw)
            )
        }
        // Title + query twins.
        assertEquals(
            setOf(3, 4, 5),
            titleCombinedBookVolumeNumbers(
                "Bahar jild 3 to 5"
            )
        )
        assertEquals(
            setOf(3, 4, 5),
            books().volumeNumbers(
                BookEntry(title = "Bahar jild 3 to 5")
            )
        )
        assertNull(books().requestedVolume("jild 3 to 5"))
        assertNull(books().requestedVolume("jild 3 and 4"))
        val combinedRow = BookEntry(
            id = "c", title = "Bahar jild 3 to 5"
        )
        assertEquals(
            listOf(combinedRow),
            books().filterToVolume(
                listOf(combinedRow), 4
            )
        )
        // All-equal word forms are that volume.
        assertEquals(3, boundedBookVolumeNumber("3 to 3"))
        assertEquals("3", normalizeBookVolume("3 and 3"))
        assertEquals(
            3, books().requestedVolume("jild 3 to 3")
        )
        // Unsafe word range keeps its label whole.
        assertTrue(isCombinedLikeBookVolume("جلد 3 to 1001"))
        assertNull(boundedBookVolumeNumber("جلد 3 to 1001"))
        assertEquals(
            "جلد 3 to 1001",
            normalizeBookVolume("جلد 3 to 1001")
        )
        assertEquals(
            unsafeCombinedBookVolumeKey("جلد 3-5/7"),
            unsafeCombinedBookVolumeKey("جلد 3 to 5/7")
        )
        assertEquals(
            unsafeCombinedBookVolumeKey("جلد 3/5/7"),
            unsafeCombinedBookVolumeKey("جلد 3 and 5/7")
        )
        // Dedup twins meet.
        assertEquals(
            books().bookDedupKey(
                BookEntry(title = "Bahar jild 3-5")
            ),
            books().bookDedupKey(
                BookEntry(title = "Bahar jild 3 to 5")
            )
        )
        assertEquals(
            books().bookDedupKey(
                BookEntry(title = "Bahar jild 3/5")
            ),
            books().bookDedupKey(
                BookEntry(title = "Bahar jild 3 and 5")
            )
        )
        // Legit preserved: no volume word, or no
        // digit after the separator.
        assertTrue(
            books().volumeNumbers(
                BookEntry(title = "Bahar and 4")
            ).isEmpty()
        )
        assertEquals(
            3,
            books().requestedVolume("jild 3 and counting")
        )
        assertEquals(
            3, books().requestedVolume("jild 3 today 5")
        )
        assertEquals(
            "3 and counting",
            normalizeBookVolume("3 and counting")
        )
    }

    // F2 (P3): the mark family folds whole, and
    // the hawala label judge reads the same
    // shared predicate as the fold.
    @Test
    fun markFamilySharedFoldAndHawala() {
        val marks = listOf(
            "\u180B", "\u180C", "\u180D",
            "\u1AB0", "\u1AFF", "\u1DC0", "\u1DFF",
            "\u0488", "\u0489", "\u06DE", "\u06E9",
            "\uFFFD"
        )
        for (mark in marks) {
            assertEquals(
                mark, "طالبہ",
                stripArabicDiacritics("طالب${mark}ہ")
            )
            assertEquals(
                mark, "girls",
                books().parseAudience("طالب${mark}ہ")
            )
            assertEquals(
                mark, "کتاب",
                LocalDataSync.boundedHawalaReference(
                    "حوال${mark}ہ: کتاب"
                )
            )
        }
        // The hawala judge behind the fold:
        // combining acute / honorific / high
        // hamza / grapheme joiner in the label.
        for (mark in listOf(
            "\u0301", "\u0610", "\u0615",
            "\u0674", "\u034F"
        )) {
            assertEquals(
                mark, "کتاب",
                LocalDataSync.boundedHawalaReference(
                    "حوال${mark}ہ: کتاب"
                )
            )
        }
    }

    // F3 (P3): natural both-audience forms
    // canonicalise, match both and reach the
    // DAO fetch; content words stay raw.
    @Test
    fun naturalBothCoedUnisexNeutralHarAam() =
        runBlocking {
            val forms = listOf(
                "mixed class", "co-ed", "coed",
                "unisex", "gender neutral",
                "gender-neutral", "har kisi ke liye",
                "aam audience", "ہر کسی کے لیے"
            )
            for (raw in forms) {
                assertTrue(
                    raw,
                    LocalDataSync
                        .canonicalImportAudience(raw) in
                        setOf("students", "general")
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
            }
            for (raw in listOf(
                "general knowledge",
                "unisex knowledge", "har teacher",
                "aam knowledge", "mixed knowledge"
            )) {
                assertEquals(
                    raw, raw,
                    LocalDataSync
                        .canonicalImportAudience(raw)
                )
            }
            assertEquals(
                "girls",
                LocalDataSync
                    .canonicalImportAudience("every girl")
            )
            db.localBookDao().insertAll(
                forms.mapIndexed { i, audience ->
                    LocalBookEntity(
                        id = "form_$i", title = "کتاب",
                        darja = "خاصہ اول",
                        audience = audience
                    )
                }
            )
            val fetched = db.localBookDao()
                .searchAudienceDarja(
                    buildAudienceDarjaQuery(
                        "خاصہ اول", null, "girls",
                        listOf("girls", "طالبات"), 50
                    )
                ).map { it.id }.toSet()
            assertEquals(
                forms.indices.map { "form_$it" }.toSet(),
                fetched
            )
        }

    // F4 (P3): hawala slash/underscore/plus/
    // asterisk/backslash separators, the new
    // bracket pairs in hawala + ordinal dedup,
    // ordinal * # @ % ^ separators and the
    // & + ~ ; volume-word gaps.
    @Test
    fun hawalaAndOrdinalSharedSeparatorsBrackets() {
        for (sep in listOf("/", "_", "+", "*", "\\")) {
            assertEquals(
                sep, "کتاب",
                LocalDataSync.boundedHawalaReference(
                    "حوالہ${sep}کتاب"
                )
            )
            assertEquals(
                sep, "کتاب",
                LocalDataSync.boundedHawalaReference(
                    "حوالہ $sep کتاب"
                )
            )
        }
        val pairs = listOf(
            "\u3016" to "\u3017",
            "\u3018" to "\u3019",
            "\u301A" to "\u301B",
            "\uFF62" to "\uFF63",
            "\u27EA" to "\u27EB"
        )
        val plainList = books().bookDedupKey(
            BookEntry(
                title = "Bahar part first and second"
            )
        )
        val plainSingle = books().bookDedupKey(
            BookEntry(title = "Bahar part first")
        )
        for ((open, close) in pairs) {
            assertEquals(
                open, "کتاب",
                LocalDataSync.boundedHawalaReference(
                    "${open}حوالہ: کتاب$close"
                )
            )
            assertEquals(
                open, "",
                LocalDataSync.boundedHawalaReference(
                    "${open}حوالہ:$close"
                )
            )
            assertEquals(
                open, plainList,
                books().bookDedupKey(
                    BookEntry(
                        title = "Bahar part ${open}" +
                            "first and second$close"
                    )
                )
            )
            assertEquals(
                open, plainSingle,
                books().bookDedupKey(
                    BookEntry(
                        title =
                            "Bahar part ${open}first$close"
                    )
                )
            )
        }
        for (sep in listOf("*", "#", "@", "%", "^")) {
            assertEquals(
                sep, plainList,
                books().bookDedupKey(
                    BookEntry(
                        title =
                            "Bahar part first${sep}second"
                    )
                )
            )
        }
        for (gap in listOf("&", "+", "~", ";")) {
            assertEquals(
                gap, plainList,
                books().bookDedupKey(
                    BookEntry(
                        title = "Bahar part${gap}first" +
                            " and second"
                    )
                )
            )
            assertEquals(
                gap, plainSingle,
                books().bookDedupKey(
                    BookEntry(
                        title = "Bahar part${gap}first"
                    )
                )
            )
        }
        // Possessive content still never strips.
        assertEquals(
            "حوالہ کی کتاب",
            LocalDataSync.boundedHawalaReference(
                "حوالہ کی کتاب"
            )
        )
    }

    // F5 (P3): پشتو and اللغة العربية /
    // زبان اردو canonicalise on import and
    // config alike.
    @Test
    fun languagePashtoArabicPrefixZaban() {
        assertEquals(
            "ps",
            LocalDataSync.canonicalImportLanguage("پشتو")
        )
        assertEquals(
            "ps",
            LocalDataSync.canonicalImportLanguage("پښتو")
        )
        assertEquals(
            "ps",
            LocalDataSync.canonicalImportLanguage("پختو")
        )
        for ((raw, expected) in listOf(
            "اللغة العربية" to "ar",
            "زبان اردو" to "ur",
            "اردو زبان" to "ur",
            "زبان عربی" to "ar",
            "زبان انگریزی" to "en"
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
        // Sole config entry no longer empties
        // the picker.
        assertEquals(
            listOf("ar"),
            parseConfigLanguages(
                mapOf(
                    "languages" to
                        listOf("اللغة العربية")
                )
            )
        )
        assertEquals(
            "spanish",
            LocalDataSync.canonicalImportLanguage(
                "spanish"
            )
        )
    }

    // F6 (P3): Urdu/Arabic-Indic digit stamps
    // parse everywhere; past 8,192 zeros the
    // parser and the cheap judge agree.
    @Test
    fun timestampUrduDigitsAndLongZeroRun() {
        val futureSec = (now + day) / 1_000L
        val urduSec = futureSec.toString().map { c ->
            if (c.isDigit()) '\u06F0' + (c - '0') else c
        }.joinToString("")
        assertEquals(
            futureSec * 1_000L,
            AnnouncementParser.parseTimestampMillis(
                mapOf("seconds" to urduSec), 0L
            )
        )
        assertEquals(
            futureSec * 1_000L,
            AnnouncementParser.parseTimestampMillis(
                JSONObject().put("seconds", urduSec),
                0L
            )
        )
        val stamp = 1_767_225_600_000L
        val urduStamp = stamp.toString().map { c ->
            if (c.isDigit()) '\u06F0' + (c - '0') else c
        }.joinToString("")
        val arabicStamp = stamp.toString().map { c ->
            if (c.isDigit()) '\u0660' + (c - '0') else c
        }.joinToString("")
        assertEquals(
            stamp,
            AnnouncementParser.parseTimestampMillis(
                urduStamp, 0L
            )
        )
        assertEquals(
            stamp,
            AnnouncementParser.parseTimestampMillis(
                arabicStamp, 0L
            )
        )
        // >8,192 zeros: parser and cheap slot
        // judge read the same millis.
        val longStamp = "0".repeat(9_000) + stamp
        assertEquals(
            stamp,
            AnnouncementParser.parseTimestampMillis(
                longStamp, 0L
            )
        )
        assertEquals(
            futureSec * 1_000L,
            AnnouncementParser.parseTimestampMillis(
                mapOf(
                    "seconds" to
                        "0".repeat(9_000) + futureSec
                ),
                0L
            )
        )
        assertEquals(
            now,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    historyRaw(
                        "\"" + "0".repeat(9_000) +
                            now + "\""
                    ),
                    now
                )
        )
        // Urdu-digit string stamp in the slot.
        val urduNow = now.toString().map { c ->
            if (c.isDigit()) '\u06F0' + (c - '0') else c
        }.joinToString("")
        assertEquals(
            now,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    historyRaw("\"$urduNow\""), now
                )
        )
    }

    // F7 (P3): org.json-lenient forms rank
    // fresh like the real parse. (Round 52:
    // raw LF/CR/controls in a string and any
    // escape are org.json-accepted — the old
    // malformed premise was wrong.)
    @Test
    fun malformedSlotControlAndLenientForms() {
        assertEquals(
            now,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    historyRaw(now.toString()), now
                )
        )
        val malformed = listOf(
            // Bad unicode escape still malformed.
            "[{\"announcement\":{\"id\":\"fresh1\"," +
                "\"title\":\"T\\uZZZZ\"," +
                "\"body\":\"B\"}," +
                "\"recordedAtMillis\":$now}]"
        )
        for (raw in malformed) {
            assertEquals(
                raw.take(48), 0L,
                AnnouncementHistoryStore
                    .cheapHistorySlotRecency(raw, now)
            )
        }
        val lenient = listOf(
            // Raw LF/CR inside the title string.
            "[{\"announcement\":{\"id\":\"fresh1\"," +
                "\"title\":\"T\nX\",\"body\":\"B\"}," +
                "\"recordedAtMillis\":$now}]",
            "[{\"announcement\":{\"id\":\"fresh1\"," +
                "\"title\":\"T\rX\",\"body\":\"B\"}," +
                "\"recordedAtMillis\":$now}]",
            // Any escape accepted (\x -> x).
            "[{\"announcement\":{\"id\":\"fresh1\"," +
                "\"title\":\"T\\x\",\"body\":\"B\"}," +
                "\"recordedAtMillis\":$now}]",
            // Unquoted keys and values.
            "[{announcement:{id:fresh1,title:T," +
                "body:B},recordedAtMillis:$now}]",
            // Single-quoted strings.
            "[{'announcement':{'id':'fresh1'," +
                "'title':'T','body':'B'}," +
                "'recordedAtMillis':$now}]",
            // Line + block + hash comments.
            "/*c*/[{//c\n\"announcement\":" +
                "{\"id\":\"fresh1\",\"title\":\"T\"," +
                "\"body\":\"B\"},#c\n" +
                "\"recordedAtMillis\":$now}]",
            // BOM before the array.
            "\uFEFF" + historyRaw(now.toString()),
            // \' escape in a double-quoted string.
            "[{\"announcement\":{\"id\":\"fresh1\"," +
                "\"title\":\"T\\'x\",\"body\":\"B\"}," +
                "\"recordedAtMillis\":$now}]"
        )
        for (raw in lenient) {
            assertEquals(
                raw.take(48), now,
                AnnouncementHistoryStore
                    .cheapHistorySlotRecency(raw, now)
            )
        }
    }

    // F8 (P4): the raw-row pre-filter returns
    // exactly what convert-then-filter returns
    // (audience/type/stored-darja decisions,
    // blank-audience keyword fallback, false
    // forms), and a genuine row behind false
    // forms still reaches the judge. The
    // >5,000-false-forms residual stays
    // accepted (shipped largest darja 362).
    @Test
    fun audienceFetchPreFilterEquivalence() {
        val entities = listOf(
            LocalBookEntity(
                id = "false_general", title = "کتاب",
                darja = "خاصہ اول",
                audience = "general knowledge"
            ),
            LocalBookEntity(
                id = "genuine_girls", title = "کتاب",
                darja = "خاصہ اول", audience = "girls"
            ),
            LocalBookEntity(
                id = "blank_kw_girls",
                title = "طالبات کتاب",
                darja = "خاصہ اول", audience = null
            ),
            LocalBookEntity(
                id = "blank_kw_boys",
                title = "طلبہ کتاب",
                darja = "خاصہ اول", audience = "  "
            ),
            LocalBookEntity(
                id = "wrong_darja", title = "کتاب",
                darja = "عامہ اول", audience = "girls"
            ),
            LocalBookEntity(
                id = "notes_girls", title = "کتاب",
                type = "notes",
                darja = "خاصہ اول", audience = "girls"
            ),
            LocalBookEntity(
                id = "both_form", title = "کتاب",
                darja = "خاصہ اول",
                audience = "gender neutral"
            )
        )
        val filters = BookRepository.SmartFilters(
            darjaLabel = "خاصہ اول",
            audience = "girls",
            requestedType = "book"
        )
        val expected = entities
            .map { it.toBookEntry() }
            .filter { books().matchesFilters(it, filters) }
            .map { it.id }
        assertEquals(
            expected,
            books().filterAudienceFetch(
                entities, filters, limit = 50
            ).map { it.id }
        )
        assertEquals(
            listOf(
                "genuine_girls", "blank_kw_girls",
                "both_form"
            ),
            expected
        )
        assertFalse("false_general" in expected)
        assertTrue(
            BookRepository.AUDIENCE_DARJA_FETCH_LIMIT ==
                5_000
        )
    }

    // Starter v12 still imports whole.
    @Test
    fun starterV12StillImports() {
        val text = context.assets
            .open("local-data/starter-v12.json")
            .bufferedReader().use { it.readText() }
        val root = JSONObject(text)
        assertEquals(12, root.optInt("version"))
        assertEquals(
            2_220,
            LocalDataSync.parseQaArray(
                root.optJSONArray("qa")
            ).size
        )
        assertEquals(
            1_553,
            LocalDataSync.parseBookArray(
                root.optJSONArray("notes")
            ).size
        )
        assertEquals(
            4_260,
            LocalDataSync.parseBookArray(
                root.optJSONArray("books")
            ).size
        )
    }
}
