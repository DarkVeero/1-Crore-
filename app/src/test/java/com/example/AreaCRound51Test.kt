package com.example

import android.content.Context
import androidx.compose.ui.text.LinkAnnotation
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementParser
import com.example.announcements.OrderedIdListStore
import com.example.announcements.containsUrlBidiControl
import com.example.announcements.isValidHttpUrlWithHost
import com.example.announcements.stripUrlFormatControls
import com.example.data.local.AppDatabase
import com.example.data.local.LocalBookEntity
import com.example.data.local.boundedBookVolumeNumber
import com.example.data.local.buildAudienceDarjaQuery
import com.example.data.local.combinedBookVolumeNumbers
import com.example.data.local.isCombinedLikeBookVolume
import com.example.data.local.normalizeBookVolume
import com.example.data.local.ordinalPairBookVolumeNumbers
import com.example.data.local.stripArabicDiacritics
import com.example.data.local.titleCombinedBookVolumeNumbers
import com.example.data.local.unsafeCombinedBookVolumeKey
import com.example.qa.BookEntry
import com.example.qa.BookRepository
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

// Round 51 Area C regression tests (written, not
// run here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound51Test {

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

    private fun linkUrls(body: String): List<String> {
        val linkified = buildLinkifiedAnnouncementBody(body)
        return linkified.getLinkAnnotations(0, linkified.length)
            .map { (it.item as LinkAnnotation.Url).url }
    }

    // F1 (P3): تک/till/اور digit ranges and
    // lists, ordinal parity with سے/اور/and.
    @Test
    fun volumeTakTillAurDigitAndOrdinal() {
        for ((raw, expected) in listOf(
            "جلد 3 سے 5 تک" to setOf(3, 4, 5),
            "جلد 3 تک 5" to setOf(3, 4, 5),
            "3 سے 5 تک" to setOf(3, 4, 5),
            "jild 3 till 5" to setOf(3, 4, 5),
            "3 until 5" to setOf(3, 4, 5),
            "3 thru 5" to setOf(3, 4, 5),
            "3 through 5" to setOf(3, 4, 5),
            "جلد 3 اور 4" to setOf(3, 4),
            "jild 3 aur 4" to setOf(3, 4),
            "جلد 3;4" to setOf(3, 4),
            "3؛4" to setOf(3, 4),
            "3；5" to setOf(3, 5)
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
                "Bahar جلد 3 سے 5 تک"
            )
        )
        assertEquals(
            setOf(3, 4),
            books().volumeNumbers(
                BookEntry(title = "Bahar jild 3 aur 4")
            )
        )
        assertNull(books().requestedVolume("جلد 3 سے 5 تک"))
        assertNull(books().requestedVolume("jild 3 till 5"))
        assertNull(books().requestedVolume("jild 3 aur 4"))
        // All-equal تک form is that volume.
        assertEquals(3, boundedBookVolumeNumber("3 سے 3 تک"))
        assertEquals("3", normalizeBookVolume("3 سے 3 تک"))
        // Unsafe تک range keeps its label whole
        // and keys like its hyphen twin.
        assertTrue(isCombinedLikeBookVolume("جلد 3 سے 1001 تک"))
        assertNull(boundedBookVolumeNumber("جلد 3 سے 1001 تک"))
        assertEquals(
            "جلد 3 سے 1001 تک",
            normalizeBookVolume("جلد 3 سے 1001 تک")
        )
        assertEquals(
            unsafeCombinedBookVolumeKey("جلد 3-5/7"),
            unsafeCombinedBookVolumeKey("جلد 3 تک 5/7")
        )
        // Dedup twins meet, تک never stranded.
        assertEquals(
            books().bookDedupKey(
                BookEntry(title = "Bahar جلد 3 سے 5 تک")
            ),
            books().bookDedupKey(
                BookEntry(title = "Bahar jild 3-5")
            )
        )
        assertEquals(
            books().bookDedupKey(
                BookEntry(title = "Bahar jild 3 aur 4")
            ),
            books().bookDedupKey(
                BookEntry(title = "Bahar jild 3/4")
            )
        )
        // Ordinal parity: سے/اور/and/till.
        for ((raw, expected) in listOf(
            "حصہ اول سے سوم" to setOf(1, 2, 3),
            "حصہ اول اور دوم" to setOf(1, 2),
            "حصہ اول سے سوم تک" to setOf(1, 2, 3),
            "اول سے سوم تک حصہ" to setOf(1, 2, 3),
            "حصہ اول تک سوم" to setOf(1, 2, 3),
            "hissa awwal aur doum" to setOf(1, 2),
            "hissa awwal se soum" to setOf(1, 2, 3),
            "part first till third" to setOf(1, 2, 3),
            "part first until third" to setOf(1, 2, 3),
            "part first and second" to setOf(1, 2)
        )) {
            assertEquals(
                raw, expected,
                ordinalPairBookVolumeNumbers(raw)
            )
        }
        assertNull(boundedBookVolumeNumber("حصہ اول سے سوم"))
        assertEquals(
            "حصہ اول اور دوم",
            normalizeBookVolume("حصہ اول اور دوم")
        )
        assertNull(books().requestedVolume("حصہ اول اور دوم"))
        assertEquals(
            books().bookDedupKey(
                BookEntry(title = "Bahar حصہ اول سے سوم تک")
            ),
            books().bookDedupKey(
                BookEntry(title = "Bahar part first-third")
            )
        )
        assertEquals(
            books().bookDedupKey(
                BookEntry(title = "Bahar حصہ اول اور دوم")
            ),
            books().bookDedupKey(
                BookEntry(
                    title = "Bahar part first and second"
                )
            )
        )
        // Legit preserved: no digit after the
        // separator, no volume word, darja pair.
        assertEquals(
            3,
            books().requestedVolume("jild 3 and counting")
        )
        assertEquals(
            3,
            books().requestedVolume(
                "jild 3 till further notice"
            )
        )
        assertTrue(
            books().volumeNumbers(
                BookEntry(title = "Bahar and 4")
            ).isEmpty()
        )
        assertTrue(
            ordinalPairBookVolumeNumbers("عامہ اول اور دوم")
                .isEmpty()
        )
        assertTrue(
            ordinalPairBookVolumeNumbers("عامہ اول سے سوم")
                .isEmpty()
        )
    }

    // F2 (P3): remaining both-audience forms
    // canonicalise + reach the DAO fetch;
    // ladkiyan and oblique plurals parse.
    @Test
    fun bothAudienceFormsAndLadkiyan() = runBlocking {
        val forms = listOf(
            "co-educational", "coeducation",
            "coeducational", "anyone", "anybody",
            "sabhi ke liye", "mixed-sex",
            "both sexes", "either gender",
            "public ke liye", "sab logon ke liye"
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
        // ladke aur ladkiyan is both, never
        // boys-only; oblique plurals symmetric.
        assertEquals(
            "students",
            LocalDataSync.canonicalImportAudience(
                "ladke aur ladkiyan"
            )
        )
        assertNull(books().parseAudience("ladke aur ladkiyan"))
        assertEquals("girls", books().parseAudience("ladkiyan"))
        assertEquals("girls", books().parseAudience("ladkiyon"))
        assertEquals("girls", books().parseAudience("larkiyon"))
        assertEquals("boys", books().parseAudience("ladkon"))
        assertEquals("boys", books().parseAudience("larkon"))
        // Content words stay raw.
        for (raw in listOf(
            "general knowledge", "har teacher",
            "either teacher", "sabhi teacher"
        )) {
            assertEquals(
                raw, raw,
                LocalDataSync.canonicalImportAudience(raw)
            )
        }
        db.localBookDao().insertAll(
            forms.mapIndexed { i, audience ->
                LocalBookEntity(
                    id = "form_$i", title = "کتاب",
                    darja = "خاصہ اول",
                    audience = audience
                )
            } + LocalBookEntity(
                id = "ladkiyan_row", title = "کتاب",
                darja = "خاصہ اول",
                audience = "ladkiyan"
            )
        )
        val fetched = db.localBookDao()
            .searchAudienceDarja(
                buildAudienceDarjaQuery(
                    "خاصہ اول", null, "girls",
                    BookRepository.GIRLS_AUDIENCE_WORDS,
                    50
                )
            ).map { it.id }.toSet()
        assertEquals(
            forms.indices.map { "form_$it" }.toSet() +
                "ladkiyan_row",
            fetched
        )
    }

    // F3 (P3): Arabic language names, لسان,
    // zuban-e-, medium/in, pashtu.
    @Test
    fun languageArabicNamesAndPrefixes() {
        for ((raw, expected) in listOf(
            "اللغة الإنجليزية" to "en",
            "اللغة الأردية" to "ur",
            "إنجليزية" to "en",
            "أردية" to "ur",
            "لسان اردو" to "ur",
            "zuban-e-urdu" to "ur",
            "medium urdu" to "ur",
            "in urdu" to "ur",
            "in english" to "en",
            "medium arabic" to "ar"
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
            "ps",
            LocalDataSync.canonicalImportLanguage("pashtu")
        )
        // Sole config entry no longer empties
        // the picker.
        assertEquals(
            listOf("en"),
            parseConfigLanguages(
                mapOf(
                    "languages" to
                        listOf("اللغة الإنجليزية")
                )
            )
        )
        assertEquals(
            listOf("ur"),
            parseConfigLanguages(
                mapOf(
                    "languages" to
                        listOf("اللغة الأردية")
                )
            )
        )
        // Content guard: medium/in drop only
        // in the exact two-token form.
        assertNull(canonicalConfigLanguage("in urdu class"))
        assertNull(
            canonicalConfigLanguage("medium english notes")
        )
        assertEquals(
            "in",
            LocalDataSync.canonicalImportLanguage(
                "in urdu class"
            )
        )
        assertEquals(
            "spanish",
            LocalDataSync.canonicalImportLanguage("spanish")
        )
    }

    // F4 (P3): cheap scanner matches org.json
    // both ways — =/=>, ; separators, hex
    // stamp, raw tab/control in strings.
    @Test
    fun cheapScannerOrgJsonParity() {
        val lenient = listOf(
            // = key separator.
            "[{\"announcement\"={\"id\"=\"fresh1\"," +
                "\"title\"=\"T\",\"body\"=\"B\"}," +
                "\"recordedAtMillis\"=$now}]",
            // => key separator.
            "[{\"announcement\"=>{\"id\"=>\"fresh1\"," +
                "\"title\"=>\"T\",\"body\"=>\"B\"}," +
                "\"recordedAtMillis\"=>$now}]",
            // ; between fields.
            "[{\"announcement\":{\"id\":\"fresh1\";" +
                "\"title\":\"T\";\"body\":\"B\"};" +
                "\"recordedAtMillis\":$now}]",
            // ; between entries.
            "[{\"announcement\":{\"id\":\"old1\"," +
                "\"title\":\"T\",\"body\":\"B\"}," +
                "\"recordedAtMillis\":1};" +
                "{\"announcement\":{\"id\":\"fresh1\"," +
                "\"title\":\"T\",\"body\":\"B\"}," +
                "\"recordedAtMillis\":$now}]",
            // Hex stamp literal.
            historyRaw("0x" + now.toString(16)),
            historyRaw("0X" + now.toString(16).uppercase()),
            // Raw tab inside the title string.
            "[{\"announcement\":{\"id\":\"fresh1\"," +
                "\"title\":\"T\tX\",\"body\":\"B\"}," +
                "\"recordedAtMillis\":$now}]",
            // Raw U+0001 inside the title string.
            "[{\"announcement\":{\"id\":\"fresh1\"," +
                "\"title\":\"T\u0001X\",\"body\":\"B\"}," +
                "\"recordedAtMillis\":$now}]"
        )
        for (raw in lenient) {
            assertEquals(
                raw.take(48), now,
                AnnouncementHistoryStore
                    .cheapHistorySlotRecency(raw, now)
            )
        }
        // Quoted hex stays a String in org.json
        // (optLong fails) — cheap agrees at 0.
        assertEquals(
            0L,
            AnnouncementHistoryStore.cheapHistorySlotRecency(
                historyRaw("\"0x" + now.toString(16) + "\""),
                now
            )
        )
        // Round 52: raw LF/CR in a string is
        // org.json-accepted, ranks fresh.
        for (bad in listOf("\n", "\r")) {
            assertEquals(
                now,
                AnnouncementHistoryStore
                    .cheapHistorySlotRecency(
                        "[{\"announcement\":" +
                            "{\"id\":\"fresh1\"," +
                            "\"title\":\"T${bad}X\"," +
                            "\"body\":\"B\"}," +
                            "\"recordedAtMillis\":$now}]",
                        now
                    )
            )
        }
        // The field-stamp scan agrees on =/=>/hex.
        val stamps = OrderedIdListStore
            .boundedJsonFieldStampMax(
                "{\"lastShownAtMillis\"=>0x" +
                    now.toString(16) + "}",
                setOf("lastShownAtMillis"),
                fieldDepth = 1,
                maxScanChars = 100_000
            )
        assertEquals(now, stamps["lastShownAtMillis"])
    }

    // F5 (P3): Mn drops generally, new bracket
    // pairs and ؟/! /•/·/、/。 separators share
    // the one tables.
    @Test
    fun markBracketSeparatorGaps() {
        val marks = listOf(
            "\u08D3", "\u08E1", "\u08E3", "\u0902",
            "\u0483", "\u0487", "\u1CD0", "\u1CF9",
            // Supplementary-plane Mn (U+1D17B).
            "\uD834\uDD7B"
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
        // Legit text folds as before: airaab
        // drops, the aspirate ھ survives.
        assertEquals("درود", stripArabicDiacritics("دُرُود"))
        assertEquals("کھانا", stripArabicDiacritics("کھانا"))
        val pairs = listOf(
            "\u300E" to "\u300F",
            "\uFF5F" to "\uFF60",
            "\u27E6" to "\u27E7",
            "\u27E8" to "\u27E9",
            "\uFD3F" to "\uFD3E"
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
        for (sep in listOf(
            "؟", "?", "？", "!", "！", "•", "·",
            "、", "。"
        )) {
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
        // Possessive content still never strips.
        assertEquals(
            "حوالہ کی کتاب",
            LocalDataSync.boundedHawalaReference(
                "حوالہ کی کتاب"
            )
        )
    }

    // F6 (P4): every Nd digit script in stamps
    // and volumes, fullwidth operators, ٫.
    @Test
    fun digitScriptsStampsAndVolumes() {
        val futureSec = (now + day) / 1_000L
        fun inScript(value: Long, zero: Char): String =
            value.toString().map { c ->
                if (c.isDigit()) zero + (c - '0') else c
            }.joinToString("")
        // Devanagari / Gurmukhi / Bengali seconds.
        for (zero in listOf('\u0966', '\u0A66', '\u09E6')) {
            assertEquals(
                zero.toString(),
                futureSec * 1_000L,
                AnnouncementParser.parseTimestampMillis(
                    mapOf(
                        "seconds" to
                            inScript(futureSec, zero)
                    ),
                    0L
                )
            )
        }
        val stamp = 1_767_225_600_000L
        // Supplementary-plane Nd (Osmanya).
        val osmanya = stamp.toString().map { c ->
            String(
                Character.toChars(0x104A0 + (c - '0'))
            )
        }.joinToString("")
        assertEquals(
            stamp,
            AnnouncementParser.parseTimestampMillis(
                osmanya, 0L
            )
        )
        // Fullwidth operators and exponent, ٫.
        // Round 54 Area C (F6): the leading
        // fullwidth plus is no stamp (Round
        // 53 F4 supersedes this reading);
        // the fullwidth digits/dot twin
        // without the plus still reads.
        assertNull(
            OrderedIdListStore.parseBoundedStampText(
                "＋１７６７．５"
            )
        )
        assertEquals(
            1767L,
            OrderedIdListStore.parseBoundedStampText(
                "１７６７．５"
            )
        )
        assertEquals(
            stamp,
            OrderedIdListStore.parseBoundedStampText(
                "1767225600ｅ3"
            )
        )
        assertEquals(
            1_767_225_600L,
            OrderedIdListStore.parseBoundedStampText(
                "1767225600٫5"
            )
        )
        // Thousands separators stay null, both
        // scripts alike.
        assertNull(
            OrderedIdListStore.parseBoundedStampText(
                "1٬767"
            )
        )
        assertNull(
            OrderedIdListStore.parseBoundedStampText(
                "1,767"
            )
        )
        // Cheap slot string stamp in Devanagari.
        assertEquals(
            now,
            AnnouncementHistoryStore.cheapHistorySlotRecency(
                historyRaw(
                    "\"" + inScript(now, '\u0966') + "\""
                ),
                now
            )
        )
        // Volumes in other digit scripts.
        assertEquals(3, boundedBookVolumeNumber("جلد ३"))
        assertEquals("3", normalizeBookVolume("جلد ३"))
        assertEquals(
            setOf(3, 4, 5),
            combinedBookVolumeNumbers("جلد ३ से ५ तक")
        )
        // Arabic decimal volume judged whole.
        assertNull(boundedBookVolumeNumber("جلد ۲٫۵"))
        assertEquals(2, boundedBookVolumeNumber("جلد ۲٫۰"))
    }

    // F7 (P4): tag/Cf invisibles reject in
    // URLs, stop linkify, strip from labels.
    @Test
    fun urlLabelInvisibleGaps() {
        val invisibles = listOf(
            "\uDB40\uDC01", // U+E0001 language tag
            "\uDB40\uDC61", // U+E0061 tag letter
            "\uDB40\uDC7F", // U+E007F cancel tag
            "\u180B", "\u180D",
            "\u0610", "\u0615",
            "\u070F", "\u0890", "\u0891",
            "\u08E2", "\u2065"
        )
        for (mark in invisibles) {
            assertTrue(
                mark,
                containsUrlBidiControl(
                    "https://example.com/a${mark}b"
                )
            )
            assertFalse(
                mark,
                isValidHttpUrlWithHost(
                    "https://example.com/a${mark}b"
                )
            )
            assertEquals(
                mark, "labelx",
                stripUrlFormatControls("label${mark}x")
            )
            assertEquals(
                mark,
                listOf("https://example.com/a"),
                linkUrls(
                    "parho https://example.com/a" +
                        "${mark}b abhi"
                )
            )
        }
        // Legit Urdu text/linkify unbroken: the
        // link opens whole, ZWNJ outside the
        // URL stays in the displayed body.
        val body = "کتاب\u200Cخانہ https://example.com/x parho"
        assertEquals(
            listOf("https://example.com/x"),
            linkUrls(body)
        )
        assertTrue(
            buildLinkifiedAnnouncementBody(body).text
                .contains("کتاب\u200Cخانہ")
        )
        assertEquals(
            1,
            linkUrls("https://example.com/کتاب").size
        )
        assertTrue(isValidHttpUrlWithHost(
            "https://example.com/x"
        ))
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
