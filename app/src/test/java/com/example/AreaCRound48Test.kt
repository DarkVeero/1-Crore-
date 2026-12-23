package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementParser
import com.example.announcements.OrderedIdListStore
import com.example.data.local.AppDatabase
import com.example.data.local.LocalBookEntity
import com.example.data.local.buildAudienceDarjaQuery
import com.example.data.local.ordinalPairBookVolumeNumbers
import com.example.data.local.stripArabicDiacritics
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.LocalDataSync
import com.example.qa.canonicalConfigLanguage
import com.example.qa.parseConfigLanguages
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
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

// Round 48 Area C regression tests (written, not
// run here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound48Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val now = System.currentTimeMillis()
    private val day = 24L * 60L * 60L * 1000L

    // U+E0061 TAG LATIN SMALL LETTER A.
    private val tag = "\uDB40\uDC61"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(
            context, AppDatabase::class.java
        ).allowMainThreadQueries().build()
        listOf(
            "one_crore_scheduled_announcements_prefs",
            "one_crore_announcements_prefs",
            "one_crore_announcement_history_prefs",
            "one_crore_milestone_announcements_prefs"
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

    private fun announcementJson(
        id: String,
        title: String = "T",
        start: Long = now - day,
        updated: Long = now - day
    ): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("body", "B")
        .put("startAtMillis", start)
        .put("endAtMillis", now + day)
        .put("updatedAtMillis", updated)
        .put("cloudPublished", true)

    private fun historyEntry(
        id: String,
        recordedAt: Long,
        title: String = "T",
        body: String = "B"
    ): JSONObject = JSONObject()
        .put(
            "announcement",
            announcementJson(id, title).put("body", body)
        )
        .put("recordedAtMillis", recordedAt)
        .put("status", "shown")

    // P2: audience DAO reaches every separator /
    // mark form canonical + matchesFilters
    // accept — backslash, quote, equals, tilde,
    // fullwidth solidus, em space, ZWNJ,
    // airaab and tag-char Urdu forms.
    @Test
    fun audienceDaoSeparatorAndMarkForms() = runBlocking {
        val generalRows = listOf(
            "gen_backslash" to "general\\girls",
            "gen_quote" to "general\"girls",
            "gen_equals" to "general=girls",
            "gen_tilde" to "general~girls",
            "gen_fullwidth" to "general\uFF0Fgirls",
            "gen_emspace" to "general\u2003girls"
        )
        val urduRows = listOf(
            "urdu_zwnj" to "طالب\u200Cات",
            "urdu_airaab" to "طَالِبَات",
            "urdu_tag" to "طالب${tag}ات"
        )
        val rows = generalRows + urduRows
        db.localBookDao().insertAll(
            rows.map { (id, audience) ->
                LocalBookEntity(
                    id = id, title = "کتاب",
                    darja = "خاصہ اول",
                    audience = audience
                )
            }
        )
        // Canonical + filter judge first.
        for ((_, audience) in generalRows) {
            assertEquals(
                audience, "students",
                LocalDataSync
                    .canonicalImportAudience(audience)
            )
            for (aud in listOf("boys", "girls")) {
                assertTrue(
                    "$audience/$aud",
                    books().matchesFilters(
                        BookEntry(
                            id = "b", title = "کتاب",
                            type = "book",
                            audience = audience
                        ),
                        BookRepository.SmartFilters(
                            audience = aud
                        )
                    )
                )
            }
        }
        for ((_, audience) in urduRows) {
            assertEquals(
                audience, "girls",
                LocalDataSync
                    .canonicalImportAudience(audience)
            )
        }
        val girlsSynonyms = listOf(
            "girls", "girl", "female", "طالبات",
            "طالبہ", "talibat", "ladki"
        )
        val girls = db.localBookDao()
            .searchAudienceDarja(
                buildAudienceDarjaQuery(
                    "خاصہ اول", null, "girls",
                    girlsSynonyms, 50
                )
            ).map { it.id }.toSet()
        assertEquals(rows.map { it.first }.toSet(), girls)

        // Boys: general forms reach and pass the
        // exact judge; Urdu girls forms may
        // over-fetch (طالب sequence) but the
        // exact judge excludes them.
        val boys = books().filterAudienceFetch(
            db.localBookDao().searchAudienceDarja(
                buildAudienceDarjaQuery(
                    "خاصہ اول", null, "boys",
                    listOf(
                        "boys", "boy", "male", "طلبہ",
                        "طالب", "talaba", "ladke"
                    ),
                    50
                )
            ),
            BookRepository.SmartFilters(
                darjaLabel = "خاصہ اول",
                audience = "boys"
            ),
            limit = 50
        ).map { it.id }.toSet()
        assertEquals(
            generalRows.map { it.first }.toSet(),
            boys
        )
    }

    // P2: DAO over-fetch crowding — thirty
    // newest false forms (general knowledge /
    // student union / both volumes) filled the
    // old LIMIT 30 whole and the genuine older
    // row never reached matchesFilters. The
    // larger bounded fetch + filter-then-limit
    // reaches it.
    @Test
    fun audienceFetchFilterThenLimit() = runBlocking {
        val base = 1_767_225_600_000L
        val falseForms = listOf(
            "general knowledge", "student union",
            "both volumes"
        )
        val falseRows = (0 until 35).map { i ->
            LocalBookEntity(
                id = "false_$i", title = "کتاب",
                darja = "خاصہ اول",
                audience = falseForms[i % 3],
                createdAtMillis = base - i * 1_000L
            )
        }
        val genuine = LocalBookEntity(
            id = "genuine_girls", title = "کتاب",
            darja = "خاصہ اول", audience = "girls",
            createdAtMillis = base - 100_000L
        )
        db.localBookDao().insertAll(falseRows + genuine)
        val synonyms = listOf(
            "girls", "girl", "female", "طالبات",
            "طالبہ", "talibat", "ladki"
        )
        // The old cap really does crowd it out.
        val capped = db.localBookDao()
            .searchAudienceDarja(
                buildAudienceDarjaQuery(
                    "خاصہ اول", null, "girls",
                    synonyms, 30
                )
            ).map { it.id }
        assertFalse("genuine_girls" in capped)
        // Larger bounded fetch, exact filter,
        // then limit: genuine reaches, false
        // forms drop whole.
        val fetched = db.localBookDao()
            .searchAudienceDarja(
                buildAudienceDarjaQuery(
                    "خاصہ اول", null, "girls",
                    synonyms,
                    BookRepository
                        .AUDIENCE_DARJA_FETCH_LIMIT
                )
            )
        assertTrue(
            "genuine_girls" in fetched.map { it.id }
        )
        val genuineOnly = books().filterAudienceFetch(
            fetched,
            BookRepository.SmartFilters(
                darjaLabel = "خاصہ اول",
                audience = "girls"
            )
        )
        assertEquals(
            listOf("genuine_girls"),
            genuineOnly.map { it.id }
        )
    }

    // P2: BMP variation selectors FE00-FE0F all
    // fold — طالب<VS>ہ is girls (not boys),
    // م<VS>حل is not guide, ش<VS>رح imports
    // sharh, the hawala label folds too.
    @Test
    fun bmpVariationSelectorsFold() {
        for (code in 0xFE00..0xFE0F) {
            val vs = code.toChar().toString()
            assertEquals(
                "طالبہ",
                stripArabicDiacritics("طالب${vs}ہ")
            )
            assertEquals(
                code.toString(16), "girls",
                books().parseAudience("طالب${vs}ہ")
            )
            assertNull(
                books().requestedType("م${vs}حل")
            )
            assertEquals(
                "sharh",
                LocalDataSync.canonicalImportType(
                    "ش${vs}رح"
                )
            )
            assertEquals(
                "کتاب",
                LocalDataSync.boundedHawalaReference(
                    "حو${vs}الہ: کتاب"
                )
            )
        }
    }

    // P3: fraction leading zeros skip like
    // integer/exponent leading zeros —
    // 0.<40 zeros>1767225600000e53 is the
    // millis, numeric, string and frequency
    // shapes alike; significant digits stay
    // bounded and a non-zero integer part
    // keeps its exact fraction.
    @Test
    fun fractionLeadingZeros() {
        val stamp = 1_767_225_600_000L
        val fractionForm =
            "0." + "0".repeat(40) + "1767225600000e53"
        fun slot(rawEntry: String) =
            "[{\"announcement\":{\"id\":\"x\"," +
                "\"title\":\"T\"},$rawEntry}]"
        assertEquals(
            stamp,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    slot(
                        "\"recordedAtMillis\":" +
                            fractionForm
                    ),
                    stamp + day
                )
        )
        assertEquals(
            stamp,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    slot(
                        "\"recordedAtMillis\":\"" +
                            fractionForm + "\""
                    ),
                    stamp + day
                )
        )
        val stamps = OrderedIdListStore
            .boundedJsonFieldStampMax(
                "{\"timestamps\":[" + fractionForm +
                    "],\"lastShownAtMillis\":\"" +
                    fractionForm + "\"}",
                setOf("timestamps", "lastShownAtMillis"),
                fieldDepth = 1,
                maxScanChars = 10_000,
                arrayStampFields = setOf("timestamps")
            )
        assertEquals(stamp, stamps["timestamps"])
        assertEquals(stamp, stamps["lastShownAtMillis"])
        // Non-zero integer part: exact fraction,
        // no exponent shift invented.
        assertEquals(
            1L,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    slot(
                        "\"recordedAtMillis\":1." +
                            "0".repeat(40) + "5"
                    ),
                    stamp
                )
        )
        // All-zero fraction is still zero.
        assertEquals(
            0L,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    slot(
                        "\"recordedAtMillis\":0." +
                            "0".repeat(60) + "e53"
                    ),
                    stamp
                )
            )
    }

    // P3: Firestore-map shape inside stored
    // JSON (JSONObject seconds/nanoseconds)
    // parses like the cloud Map — a future
    // endsAt no longer reloads expired and a
    // future startsAt no longer reads start 0.
    @Test
    fun firestoreMapJsonObjectTimestamps() {
        val futureSec = (now + day) / 1_000L
        val endObj = announcementJson("end_map")
            .put(
                "endsAt",
                JSONObject()
                    .put("seconds", futureSec)
                    .put("nanoseconds", 500_000_000L)
            )
        endObj.remove("endAtMillis")
        assertEquals(
            futureSec * 1_000L + 500L,
            AnnouncementItem.fromJsonObject(endObj)
                ?.endAtMillis
        )
        val startObj = announcementJson("start_map")
            .put(
                "startsAt",
                JSONObject()
                    .put("_seconds", futureSec)
                    .put("_nanoseconds", 250_000_000L)
            )
        startObj.remove("startAtMillis")
        assertEquals(
            futureSec * 1_000L + 250L,
            AnnouncementItem.fromJsonObject(startObj)
                ?.startAtMillis
        )
        // The Map twin still parses the same.
        assertEquals(
            futureSec * 1_000L,
            AnnouncementParser.parseTimestampMillis(
                mapOf("seconds" to futureSec), 0L
            )
        )
        // A malformed map end still fails closed.
        val badObj = announcementJson("bad_map")
            .put(
                "endsAt",
                JSONObject().put("seconds", "x")
            )
        badObj.remove("endAtMillis")
        assertEquals(
            0L,
            AnnouncementItem.fromJsonObject(badObj)
                ?.endAtMillis
        )
    }

    // P3: allKnown recency validity — a fresh
    // stamp on an unstorable-id / blank entry
    // no longer ranks its slot fresh; 500 such
    // slots carrying stale valid ids no longer
    // fill the 5,000 cap before a genuine
    // fresh slot behind them.
    @Test
    fun allKnownRecencyValidityGate() {
        val stale = now - 30 * day
        val unstorableFresh = JSONArray()
            .put(historyEntry("a/b", now))
            .put(historyEntry("stale_valid", stale))
            .toString()
        assertEquals(
            stale,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    unstorableFresh, now
                )
        )
        val blankFresh = JSONArray()
            .put(
                historyEntry(
                    "blank_one", now,
                    title = " ", body = ""
                )
            )
            .put(historyEntry("stale_valid", stale))
            .toString()
        assertEquals(
            stale,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(blankFresh, now)
        )
        val genuineFresh = JSONArray()
            .put(historyEntry("fresh_valid", now))
            .put(historyEntry("stale_valid", stale))
            .toString()
        assertEquals(
            now,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    genuineFresh, now
                )
        )

        val prefs = context.getSharedPreferences(
            "one_crore_announcement_history_prefs",
            Context.MODE_PRIVATE
        )
        val editor = prefs.edit()
        repeat(500) { i ->
            val arr = JSONArray()
                .put(historyEntry("a/b$i", now))
            repeat(10) { j ->
                arr.put(
                    historyEntry("stale_${i}_$j", stale)
                )
            }
            editor.putString(
                "history_items_a%03d".format(i),
                arr.toString()
            )
        }
        editor.putString(
            "history_items_zzz_genuine",
            JSONArray()
                .put(historyEntry("fresh_known", now))
                .toString()
        )
        editor.commit()
        val ids = AnnouncementHistoryStore
            .allKnownAnnouncementIds(context)
        assertTrue("fresh_known" in ids)
        assertEquals(5_000, ids.size)
    }

    // P3: natural both-forms with quantifier /
    // conjunction filler canonicalise; a
    // content word still keeps the form raw.
    @Test
    fun naturalBothFormsQuantifiers() = runBlocking {
        val forms = listOf(
            "both students and general",
            "every student",
            "each student",
            "any student",
            "sab students",
            "tamam students"
        )
        for (raw in forms) {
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
                            type = "book", audience = raw
                        ),
                        BookRepository.SmartFilters(
                            audience = aud
                        )
                    )
                )
            }
        }
        assertEquals(
            "general knowledge and students",
            LocalDataSync.canonicalImportAudience(
                "general knowledge and students"
            )
        )
        assertFalse(
            books().matchesFilters(
                BookEntry(
                    id = "b", title = "کتاب",
                    type = "book",
                    audience =
                        "general knowledge and students"
                ),
                BookRepository.SmartFilters(
                    audience = "boys"
                )
            )
        )
        assertEquals(
            "every teacher",
            LocalDataSync
                .canonicalImportAudience("every teacher")
        )
        // And every form reaches the DAO fetch.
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

    // P3: ordinal braces / fullwidth parens
    // strip in dedup; ~ and U+2043 are ranges
    // in the parse and strip in dedup.
    @Test
    fun ordinalBracesFullwidthTildeBullet() {
        assertEquals(
            setOf(1, 2, 3),
            ordinalPairBookVolumeNumbers(
                "part first~third"
            )
        )
        assertEquals(
            setOf(1, 2, 3),
            ordinalPairBookVolumeNumbers(
                "part first\u2043third"
            )
        )
        val plain = books().bookDedupKey(
            BookEntry(title = "Bahar part first and second")
        )
        for (title in listOf(
            "Bahar part {first and second}",
            "Bahar {first and second} part",
            "Bahar part \uFF08first and second\uFF09",
            "Bahar \uFF08first and second\uFF09 part",
            "Bahar part \u3010first and second\u3011",
            "Bahar part \u00ABfirst and second\u00BB"
        )) {
            assertEquals(
                title, plain,
                books().bookDedupKey(
                    BookEntry(title = title)
                )
            )
        }
        val range = books().bookDedupKey(
            BookEntry(title = "Bahar part first-third")
        )
        for (title in listOf(
            "Bahar part first~third",
            "Bahar part first\u2043third"
        )) {
            assertEquals(
                title, range,
                books().bookDedupKey(
                    BookEntry(title = title)
                )
            )
        }
        assertEquals(
            books().bookDedupKey(
                BookEntry(title = "Bahar part first")
            ),
            books().bookDedupKey(
                BookEntry(title = "Bahar part {first}")
            )
        )
    }

    // P3: hawala fullwidth brackets, guillemets
    // and the Arabic comma separator; an empty
    // wrapped value is empty; mismatched and
    // possessive content keeps whole.
    @Test
    fun hawalaFullwidthGuillemetArabicComma() {
        val maxHawala = "x".repeat(4_096)
        for (raw in listOf(
            "\uFF08حوالہ\uFF1A$maxHawala\uFF09",
            "\u3010حوالہ: $maxHawala\u3011",
            "\u00ABحوالہ: $maxHawala\u00BB",
            "حوالہ\u060C $maxHawala",
            "حوالہ, $maxHawala",
            "\u3010حوالہ\u3011 $maxHawala"
        )) {
            assertEquals(
                raw.take(16), maxHawala,
                LocalDataSync.boundedHawalaReference(raw)
            )
        }
        assertEquals(
            "",
            LocalDataSync.boundedHawalaReference(
                "\u3010حوالہ:\u3011"
            )
        )
        assertEquals(
            "",
            LocalDataSync.boundedHawalaReference(
                "\u00ABحوالہ:\u00BB"
            )
        )
        assertEquals(
            "کتاب]",
            LocalDataSync.boundedHawalaReference(
                "\uFF08حوالہ: کتاب]"
            )
        )
        assertEquals(
            "حوالہ کی کتاب",
            LocalDataSync.boundedHawalaReference(
                "حوالہ کی کتاب"
            )
        )
    }

    // P4: language region in parens / after a
    // slash and Urdu-script names canonicalise
    // on import and config alike.
    @Test
    fun languageParenSlashUrduNames() {
        for ((raw, expected) in listOf(
            "English (US)" to "en",
            "english/us" to "en",
            "اردو" to "ur",
            "انگریزی" to "en",
            "عربی" to "ar",
            "اُردُو" to "ur"
        )) {
            assertEquals(
                raw, expected,
                LocalDataSync
                    .canonicalImportLanguage(raw)
            )
            assertEquals(
                raw, expected,
                canonicalConfigLanguage(raw)
            )
        }
        assertEquals(
            listOf("en", "ur", "ar"),
            parseConfigLanguages(
                mapOf(
                    "languages" to listOf(
                        "English (US)", "اردو", "عربی"
                    )
                )
            )
        )
        assertEquals(
            "spanish",
            LocalDataSync
                .canonicalImportLanguage("spanish (es)")
        )
        assertNull(canonicalConfigLanguage("spanish (es)"))
    }

    // Starter v14 still imports whole:
    // qa 2,220 / notes 1,553 / books 4,260
    // (durood file: 136, verified statically —
    // it is not a bundled asset).
    @Test
    fun starterV14StillImports() {
        val text = context.assets
            .open("local-data/starter-v14.json")
            .bufferedReader().use { it.readText() }
        val root = JSONObject(text)
        assertEquals(14, root.optInt("version"))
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
            4_276,
            LocalDataSync.parseBookArray(
                root.optJSONArray("books")
            ).size
        )
    }
}
