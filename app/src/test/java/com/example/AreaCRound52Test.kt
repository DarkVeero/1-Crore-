package com.example

import android.content.Context
import androidx.compose.ui.text.LinkAnnotation
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.OrderedIdListStore
import com.example.announcements.fcmRetractKind
import com.example.announcements.fcmSyncRequested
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
import com.example.qa.GeminiBookSuggest
import com.example.qa.LocalDataSync
import com.example.qa.canonicalConfigLanguage
import com.example.qa.parseConfigLanguages
import com.example.ui.components.buildLinkifiedAnnouncementBody
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 52 Area C regression tests (written, not
// run here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound52Test {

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

    private fun entryRaw(id: String): String =
        "{\"announcement\":{\"id\":$id," +
            "\"title\":\"T\",\"body\":\"B\"}," +
            "\"recordedAtMillis\":$now}"

    private fun linkUrls(body: String): List<String> {
        val linkified = buildLinkifiedAnnouncementBody(body)
        return linkified.getLinkAnnotations(0, linkified.length)
            .map { (it.item as LinkAnnotation.Url).url }
    }

    // F1: Roman tak, digit wa, Arabic إلى/حتى,
    // up to/upto — field/title/query/normalize/
    // dedup, ordinal parity, takleef guard.
    @Test
    fun volumeTakWaIlaUptoParity() {
        for ((raw, expected) in listOf(
            "jild 3 tak 5" to setOf(3, 4, 5),
            "jild 3 se 5 tak" to setOf(3, 4, 5),
            "jild 3 wa 4" to setOf(3, 4),
            "المجلد 3 إلى 5" to setOf(3, 4, 5),
            "المجلد 3 حتى 5" to setOf(3, 4, 5),
            "volume 3 up to 5" to setOf(3, 4, 5),
            "volume 3 upto 5" to setOf(3, 4, 5),
            "3 tak 5" to setOf(3, 4, 5)
        )) {
            assertEquals(
                raw, expected,
                combinedBookVolumeNumbers(raw)
            )
            assertNull(raw, boundedBookVolumeNumber(raw))
            assertEquals(
                raw, raw, normalizeBookVolume(raw)
            )
            assertEquals(
                raw, expected,
                titleCombinedBookVolumeNumbers(
                    "Bahar $raw"
                )
            )
            assertEquals(
                raw, expected,
                books().volumeNumbers(
                    BookEntry(title = "Bahar $raw")
                )
            )
            // Query: combined request, no single
            // volume constraint.
            assertNull(raw, books().requestedVolume(raw))
        }
        // Ordinal parity.
        assertEquals(
            setOf(1, 2, 3),
            ordinalPairBookVolumeNumbers(
                "hissa awwal tak soum"
            )
        )
        assertEquals(
            setOf(1, 2, 3),
            ordinalPairBookVolumeNumbers(
                "awwal se soum tak hissa"
            )
        )
        assertEquals(
            setOf(1, 2, 3),
            ordinalPairBookVolumeNumbers(
                "الجزء الأول إلى الثالث"
            )
        )
        assertEquals(
            setOf(1, 2, 3),
            ordinalPairBookVolumeNumbers(
                "part first up to third"
            )
        )
        assertEquals(
            setOf(1, 2, 3),
            ordinalPairBookVolumeNumbers(
                "part first upto third"
            )
        )
        assertEquals(
            setOf(1, 2),
            ordinalPairBookVolumeNumbers(
                "hissa awwal wa doum"
            )
        )
        // Dedup twins meet.
        assertEquals(
            books().bookDedupKey(
                BookEntry(title = "Bahar jild 3-5")
            ),
            books().bookDedupKey(
                BookEntry(
                    title = "Bahar jild 3 se 5 tak"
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
                    title = "Bahar part first up to third"
                )
            )
        )
        // Guards: takleef is content, a digit
        // must follow the separator.
        assertEquals(
            setOf<Int>(),
            combinedBookVolumeNumbers(
                "jild 3 takleef 5"
            )
        )
        assertFalse(
            isCombinedLikeBookVolume("jild 3 takleef 5")
        )
        assertEquals(
            3,
            books().requestedVolume("jild 3 takleef")
        )
        assertEquals(
            3,
            books().requestedVolume(
                "jild 3 till further notice"
            )
        )
        // Unsafe combined key parity.
        assertEquals(
            unsafeCombinedBookVolumeKey("jild 3-5/7"),
            unsafeCombinedBookVolumeKey(
                "jild 3 tak 5 wa 7"
            )
        )
    }

    // F2: either/any/every sex, co-education,
    // sab/sabhi/tamam log, سب لوگ, ہر کوئی,
    // males/females, talib/taliba — canonical +
    // matches + DAO together, content guard.
    @Test
    fun bothAudienceSexLogAndPlurals() = runBlocking {
        val forms = listOf(
            "either sex", "any sex", "every sex",
            "co-education", "sab log", "sabhi log",
            "tamam log", "سب لوگ", "ہر کوئی",
            "har koi"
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
        assertEquals("boys", books().parseAudience("males"))
        assertEquals(
            "girls", books().parseAudience("females")
        )
        assertEquals("boys", books().parseAudience("talib"))
        assertEquals(
            "girls", books().parseAudience("taliba")
        )
        assertEquals(
            "students",
            LocalDataSync.canonicalImportAudience(
                "males and females"
            )
        )
        assertEquals(
            "students",
            LocalDataSync.canonicalImportAudience(
                "talib aur taliba"
            )
        )
        // Content guard preserved; men/women
        // stay unadded (owner decision).
        for (raw in listOf(
            "general knowledge", "har teacher",
            "sab teacher", "every teacher", "log",
            "sex", "men", "women"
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
            } + listOf(
                LocalBookEntity(
                    id = "females_row", title = "کتاب",
                    darja = "خاصہ اول",
                    audience = "females"
                ),
                LocalBookEntity(
                    id = "taliba_row", title = "کتاب",
                    darja = "خاصہ اول",
                    audience = "taliba"
                )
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
                setOf("females_row", "taliba_row"),
            fetched
        )
    }

    // F3: medium/in roman urdu, masculine
    // Arabic names, medium of instruction,
    // ژبه پښتو.
    @Test
    fun languageRomanMasculineMediumZheba() {
        for ((raw, expected) in listOf(
            "medium roman urdu" to "ur",
            "in roman urdu" to "ur",
            "اللغة الإنجليزي" to "en",
            "اللغة الأردي" to "ur",
            "إنجليزي" to "en",
            "أردي" to "ur",
            "medium of instruction urdu" to "ur",
            "medium of instruction english" to "en",
            "medium of instruction roman urdu" to "ur"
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
            LocalDataSync.canonicalImportLanguage(
                "ژبه پښتو"
            )
        )
        assertEquals(
            listOf("ur"),
            parseConfigLanguages(
                mapOf(
                    "languages" to
                        listOf("medium roman urdu")
                )
            )
        )
        // Content guard still holds.
        assertNull(canonicalConfigLanguage("in urdu class"))
        assertNull(
            canonicalConfigLanguage(
                "medium of instruction urdu class"
            )
        )
        assertNull(
            canonicalConfigLanguage("medium english notes")
        )
    }

    // F4 (P2): cheap scanner = Android org.json
    // TRUE semantics — unnecessary array
    // separators, raw controls in strings, any
    // escape, octal bare literals, unsigned hex,
    // whitespace/BOM/literal-end rules, and the
    // field scan seeing single-quoted/unquoted
    // keys + single-quoted stamp values.
    @Test
    fun cheapScannerTrueOrgJsonSemantics() {
        val entry = entryRaw("\"fresh1\"")
        val lenient = listOf(
            // Unnecessary array separators.
            "[$entry;]",
            "[$entry,,${entryRaw("\"fresh2\"")}]",
            "[,$entry]",
            // Nested unnecessary separator.
            "[{\"announcement\":{\"id\":\"fresh1\"," +
                "\"title\":\"T\",\"body\":\"B\"," +
                "\"tags\":[1;]},\"recordedAtMillis\"" +
                ":$now}]",
            // Raw LF/CR/tab/control in strings.
            "[{\"announcement\":{\"id\":\"fresh1\"," +
                "\"title\":\"T\nX\rY\tZ\u0001W\"," +
                "\"body\":\"B\"}," +
                "\"recordedAtMillis\":$now}]",
            // Any escape yields the char itself.
            "[{\"announcement\":{\"id\":\"fresh1\"," +
                "\"title\":\"T\\x\\a\\0\\ x\"," +
                "\"body\":\"B\"}," +
                "\"recordedAtMillis\":$now}]",
            // -0x10 is a String id, present.
            "[${entryRaw("-0x10")}]",
            // +123 is a String id too.
            "[${entryRaw("+123")}]",
            // a\u00A0b is one whole unquoted id.
            "[${entryRaw("a\u00A0b")}]",
            // BOM leading only.
            "\uFEFF[$entry]",
            // Comments between tokens.
            "[/*c*/$entry]//tail"
        )
        for (raw in lenient) {
            assertEquals(
                raw.take(48), now,
                AnnouncementHistoryStore
                    .cheapHistorySlotRecency(raw, now)
            )
        }
        val malformed = listOf(
            // Object trailing separator throws.
            "[{\"announcement\":{\"id\":\"fresh1\";}," +
                "\"recordedAtMillis\":$now}]",
            "[{\"announcement\":{\"id\":\"fresh1\"," +
                "\"title\":\"T\",\"body\":\"B\"}," +
                "\"recordedAtMillis\":$now;}]",
            // NBSP / U+2028 between tokens.
            "[{\"announcement\":\u00A0{\"id\":\"fresh1\"," +
                "\"title\":\"T\",\"body\":\"B\"}," +
                "\"recordedAtMillis\":$now}]",
            "[{\"announcement\":\u2028{\"id\":\"fresh1\"," +
                "\"title\":\"T\",\"body\":\"B\"}," +
                "\"recordedAtMillis\":$now}]",
            // BOM not leading.
            "[{\"announcement\":\uFEFF{\"id\":\"fresh1\"," +
                "\"title\":\"T\",\"body\":\"B\"}," +
                "\"recordedAtMillis\":$now}]",
            // Missing separator between entries.
            "[$entry $entry]",
            // Bad unicode escape.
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
        // Octal bare stamp: old, not fresh. The
        // decimal reading would cap at now.
        assertEquals(
            1_767_225_600_000L,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    historyRaw("031556666524000"), now
                )
        )
        assertEquals(
            now,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    historyRaw("31556666524000"), now
                )
        )
        // 08 is no octal (decimal fallback).
        assertEquals(
            8L,
            OrderedIdListStore.parseBoundedStampText(
                "08", allowBareLiteral = true
            )
        )
        assertEquals(
            8L,
            OrderedIdListStore.parseBoundedStampText(
                "010", allowBareLiteral = true
            )
        )
        // Quoted octal-looking string stays
        // decimal (optLong coerces the String).
        assertEquals(
            10L,
            OrderedIdListStore.parseBoundedStampText(
                "010"
            )
        )
        // Signed hex is a String: stamp judges 0.
        assertEquals(
            0L,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    historyRaw("-0x10"), now
                )
        )
        // Field scan: single-quoted/unquoted keys,
        // single-quoted stamp values, octal and
        // the frequency-array twin.
        fun fieldStamp(raw: String): Long? =
            OrderedIdListStore.boundedJsonFieldStampMax(
                raw, setOf("lastShownAtMillis"),
                fieldDepth = 1, maxScanChars = 100_000
            )["lastShownAtMillis"]
        assertEquals(
            now, fieldStamp("{'lastShownAtMillis':$now}")
        )
        assertEquals(
            now, fieldStamp("{lastShownAtMillis:$now}")
        )
        assertEquals(
            now,
            fieldStamp(
                "{\"lastShownAtMillis\":'$now'}"
            )
        )
        assertEquals(
            1_767_225_600_000L,
            fieldStamp(
                "{lastShownAtMillis:031556666524000}"
            )
        )
        val frequency = OrderedIdListStore
            .boundedJsonFieldStampMax(
                "{'timestamps':[031556666524000,'$now']}",
                setOf("timestamps"),
                fieldDepth = 1, maxScanChars = 100_000,
                arrayStampFields = setOf("timestamps")
            )
        assertEquals(now, frequency["timestamps"])
        val frequencyOctal = OrderedIdListStore
            .boundedJsonFieldStampMax(
                "{\"timestamps\":[031556666524000]}",
                setOf("timestamps"),
                fieldDepth = 1, maxScanChars = 100_000,
                arrayStampFields = setOf("timestamps")
            )
        assertEquals(
            1_767_225_600_000L,
            frequencyOctal["timestamps"]
        )
        // A comment never carries the field.
        assertEquals(
            0L,
            fieldStamp(
                "//\"lastShownAtMillis\":$now\n{}"
            ) ?: 0L
        )
    }

    // F5: supplementary marks, Mc fold, curly/
    // superscript brackets, minus/tilde/full-stop
    // separators in the one shared table.
    @Test
    fun marksBracketsSeparatorsShared() {
        // U+1D165 (Mc, supplementary) in the
        // hawala label and the fold.
        val supp = "\uD834\uDD65"
        assertEquals(
            "کتاب",
            LocalDataSync.boundedHawalaReference(
                "حوال${supp}ہ: کتاب"
            )
        )
        assertEquals(
            "طالبہ",
            stripArabicDiacritics("طالب${supp}ہ")
        )
        // Mc spacing mark folds generally.
        assertEquals(
            "طالبہ",
            stripArabicDiacritics("طالب\u093Eہ")
        )
        assertEquals(
            "girls",
            books().parseAudience("طالب\u093Eہ")
        )
        assertEquals(
            "کتاب",
            LocalDataSync.boundedHawalaReference(
                "حوال\u093Eہ: کتاب"
            )
        )
        // Legit text untouched in display paths;
        // aspirate survives the fold.
        assertEquals(
            "کھانا", stripArabicDiacritics("کھانا")
        )
        val pairs = listOf(
            "\u201C" to "\u201D",
            "\u2018" to "\u2019",
            "\u207D" to "\u207E",
            "\u208D" to "\u208E"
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
        val separators = listOf(
            "\uFF0D", "\u2212", "\u2010", "\u2011",
            "\u2012", "\u2015", "\uFE63", "\u301C",
            "\u2053", "\u223C", "\uFF0E", "\uFF61",
            "\uFE52"
        )
        for (sep in separators) {
            assertEquals(
                sep, "کتاب",
                LocalDataSync.boundedHawalaReference(
                    "حوالہ${sep}کتاب"
                )
            )
            assertEquals(
                sep, plainList,
                books().bookDedupKey(
                    BookEntry(
                        title = "Bahar part first" +
                            "${sep}second"
                    )
                )
            )
        }
    }

    // F6: No/Nl volume numerals, fraction guard,
    // fullwidth-minus stamp sign.
    @Test
    fun noNlDigitsAndMinusSign() {
        assertEquals(
            2, boundedBookVolumeNumber("جلد \u00B2")
        )
        assertEquals(
            1, boundedBookVolumeNumber("جلد \u2460")
        )
        assertEquals(
            12, boundedBookVolumeNumber("جلد \u216B")
        )
        assertEquals(
            setOf(2, 3),
            combinedBookVolumeNumbers(
                "جلد \u00B2/\u00B3"
            )
        )
        assertEquals(
            2, books().requestedVolume("bahar jild \u00B2")
        )
        assertEquals(
            12,
            books().volumeNumber(
                BookEntry(title = "Bahar jild \u216B")
            )
        )
        // Fraction is no volume, never truncated.
        assertNull(boundedBookVolumeNumber("جلد \u00BD"))
        assertEquals(
            "جلد \u00BD",
            normalizeBookVolume("جلد \u00BD")
        )
        // Stamp: single-digit No folds, Ⅻ does
        // not shift magnitude, fullwidth minus
        // signs like the plus.
        assertEquals(
            12L,
            OrderedIdListStore.parseBoundedStampText(
                "1\u00B2"
            )
        )
        assertNull(
            OrderedIdListStore.parseBoundedStampText(
                "\u216B"
            )
        )
        assertEquals(
            -5L,
            OrderedIdListStore.parseBoundedStampText(
                "\uFF0D5"
            )
        )
        assertEquals(
            -5L,
            OrderedIdListStore.parseBoundedStampText(
                "\u22125"
            )
        )
        // Round 53 Area C (F4): a leading
        // plus (fullwidth twin included) is
        // no stamp on any path — supersedes
        // the Round 52 plus-parity reading.
        assertNull(
            OrderedIdListStore.parseBoundedStampText(
                "\uFF0B5"
            )
        )
    }

    // F7: Cn tag plane invisibles — predicate,
    // linkify stop, label strip; Cn URL reject;
    // legit supplementary text preserved.
    @Test
    fun tagPlaneInvisibles() {
        val tagCn = listOf(
            "\uDB40\uDC00", // U+E0000
            "\uDB40\uDC02", // U+E0002
            "\uDB40\uDC1F" // U+E001F
        )
        for (mark in tagCn) {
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
                    "dekho https://example.com/a" +
                        "${mark}b khatam"
                )
            )
        }
        // Unassigned supplementary in a URL
        // rejects. Round 54 Area A (F1): in a
        // label it now strips too — Cn generally,
        // one predicate for strip and judge (the
        // preserved reading let a Cn-only alias
        // shadow its real alias). Assigned
        // emoji below still stays.
        val unassigned = "\uD87F\uDFFE" // U+2FFFE
        assertFalse(
            isValidHttpUrlWithHost(
                "https://example.com/a${unassigned}b"
            )
        )
        assertEquals(
            "labelx",
            stripUrlFormatControls(
                "label${unassigned}x"
            )
        )
        // Legit emoji / Urdu IRI still work.
        assertTrue(
            isValidHttpUrlWithHost(
                "https://example.com/کتاب"
            )
        )
        assertEquals(
            1,
            linkUrls("https://example.com/کتاب").size
        )
        assertEquals(
            "label\uD83D\uDD25x",
            stripUrlFormatControls(
                "label\uD83D\uDD25x"
            )
        )
    }

    // Fresh hunt: manifest fractional reject,
    // jsonDepth single-quote/comments, Gemini
    // first valid span, FCM retract/sync forms.
    @Test
    fun freshHuntManifestDepthGeminiFcm() {
        val sha = "a".repeat(64)
        fun manifest(
            version: String = "12",
            bytes: String = "1000",
            qa: String = "2220"
        ): String =
            "{\"version\":$version,\"files\":{" +
                "\"starter\":{\"url\":\"\"," +
                "\"sha256\":\"$sha\",\"bytes\":$bytes," +
                "\"entries\":{\"qa\":$qa," +
                "\"notes\":10,\"books\":20}}}}"
        val good = LocalDataSync.parseManifest(manifest())
        assertEquals(12, good?.version)
        assertEquals(1000, good?.starter?.bytes)
        assertEquals(2220, good?.starter?.qaCount)
        assertNull(
            LocalDataSync.parseManifest(
                manifest(version = "12.9")
            )
        )
        assertNull(
            LocalDataSync.parseManifest(
                manifest(bytes = "1000.9")
            )?.starter
        )
        assertNull(
            LocalDataSync.parseManifest(
                manifest(qa = "2220.9")
            )?.starter
        )
        // Integral forms still read.
        assertEquals(
            12,
            LocalDataSync.parseManifest(
                manifest(version = "12.0")
            )?.version
        )
        // Depth: brackets in single-quoted
        // strings / comments do not nest; a "
        // inside single quotes opens nothing.
        assertTrue(
            LocalDataSync.jsonDepthAcceptable(
                "{'a':'" + "[".repeat(200) + "'}"
            )
        )
        assertTrue(
            LocalDataSync.jsonDepthAcceptable(
                "// " + "[".repeat(200) + "\n{}"
            )
        )
        assertTrue(
            LocalDataSync.jsonDepthAcceptable(
                "# " + "[".repeat(200) + "\n{}"
            )
        )
        assertTrue(
            LocalDataSync.jsonDepthAcceptable(
                "{'a':'\"[[['}"
            )
        )
        assertFalse(
            LocalDataSync.jsonDepthAcceptable(
                "[".repeat(200)
            )
        )
        // Gemini: first valid span wins.
        assertEquals(
            listOf("item_1"),
            GeminiBookSuggest.parseTitles(
                "[\"item_1\"] note [see]"
            )
        )
        assertEquals(
            listOf("don't", "item_1"),
            GeminiBookSuggest.parseTitles(
                "[don't, \"item_1\"] note [see]"
            )
        )
        assertEquals(
            listOf("item_1"),
            GeminiBookSuggest.parseUnderstood(
                "{\"terms\":[],\"ids\":[\"item_1\"]}" +
                    " note {see}",
                setOf("item_1")
            ).ids
        )
        // FCM retract synonyms + sync flags.
        for (type in listOf(
            "deleted_announcement", "retracted",
            "announcement_removed", "unpublished"
        )) {
            assertEquals(
                type, "deleted",
                fcmRetractKind(mapOf("type" to type))
            )
        }
        assertNull(
            fcmRetractKind(mapOf("type" to "link"))
        )
        assertTrue(
            fcmSyncRequested(mapOf("sync" to "enabled"))
        )
        assertTrue(
            fcmSyncRequested(mapOf("sync" to "y"))
        )
        assertFalse(
            fcmSyncRequested(mapOf("sync" to "no"))
        )
    }
}
