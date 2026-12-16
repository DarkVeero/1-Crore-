package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementParser
import com.example.data.local.AppDatabase
import com.example.data.local.LocalBookEntity
import com.example.data.local.boundedBookVolumeNumber
import com.example.data.local.buildAudienceDarjaQuery
import com.example.data.local.combinedBookVolumeNumbers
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
import java.time.Instant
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

// Round 49 Area C regression tests (written, not
// run here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound49Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val now = System.currentTimeMillis()
    private val day = 24L * 60L * 60L * 1000L

    // U+E0100 VARIATION SELECTOR-17.
    private val supplementaryVs = "\uDB40\uDD00"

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

    // P2: DAO fetch reaches fullwidth-UPPER,
    // accented-Latin and ؤ-for-و audience
    // forms canonical + matchesFilters accept
    // (SQLite LOWER folds ASCII only, the old
    // literal LIKE patterns missed them).
    @Test
    fun audienceDaoFullwidthUpperAccentHamzaWaw() =
        runBlocking {
            val rows = listOf(
                "fw_girls" to "\uFF27\uFF29\uFF32\uFF2C\uFF33",
                "fw_general" to
                    "\uFF27\uFF25\uFF2E\uFF25\uFF32\uFF21\uFF2C",
                "accent_girls" to "g\u00EFrls",
                "accent_boys" to "b\u00F3ys",
                "accent_talibat" to "talib\u0101t",
                "accent_general" to "g\u00E9n\u00E9ral",
                "hamza_khawateen" to "خؤاتین",
                "hamza_boys" to "بؤائز"
            )
            // Canonical judge first.
            val canonical = mapOf(
                "fw_girls" to "girls",
                "fw_general" to "general",
                "accent_girls" to "girls",
                "accent_boys" to "boys",
                "accent_talibat" to "girls",
                "accent_general" to "general",
                "hamza_khawateen" to "girls",
                "hamza_boys" to "boys"
            )
            for ((id, audience) in rows) {
                assertEquals(
                    audience, canonical[id],
                    LocalDataSync
                        .canonicalImportAudience(audience)
                )
            }
            db.localBookDao().insertAll(
                rows.map { (id, audience) ->
                    LocalBookEntity(
                        id = id, title = "کتاب",
                        darja = "خاصہ اول",
                        audience = audience
                    )
                }
            )
            val girls = db.localBookDao()
                .searchAudienceDarja(
                    buildAudienceDarjaQuery(
                        "خاصہ اول", null, "girls",
                        listOf(
                            "girls", "girl", "female",
                            "طالبات", "طالبہ", "خواتین",
                            "گرلز", "talibat", "ladki"
                        ),
                        50
                    )
                ).map { it.id }.toSet()
            assertEquals(
                setOf(
                    "fw_girls", "fw_general",
                    "accent_girls", "accent_talibat",
                    "accent_general",
                    "hamza_khawateen"
                ),
                girls
            )
            val boys = books().filterAudienceFetch(
                db.localBookDao().searchAudienceDarja(
                    buildAudienceDarjaQuery(
                        "خاصہ اول", null, "boys",
                        listOf(
                            "boys", "boy", "male",
                            "طلبہ", "طالب", "بوائز",
                            "talaba", "ladke"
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
                setOf(
                    "fw_general", "accent_boys",
                    "accent_general", "hamza_boys"
                ),
                boys
            )
        }

    // P3: half marks / symbol combining /
    // small waw-yeh / ligature marks / Cc /
    // U+FFFC fold like airaab; the hawala
    // label folds a supplementary variation
    // selector and the ۂ/ۀ final forms.
    @Test
    fun markFamilyFolds() {
        val marks = listOf(
            "\uFE20", "\uFE2F", "\u20D0", "\u20FF",
            "\u06E5", "\u06E6", "\u0616", "\u061A",
            "\u0000", "\u0007", "\u007F", "\uFFFC"
        )
        for (mark in marks) {
            assertEquals(
                "طالبہ",
                stripArabicDiacritics("طالب${mark}ہ")
            )
            assertEquals(
                "girls",
                books().parseAudience("طالب${mark}ہ")
            )
            assertNull(
                books().requestedType("م${mark}حل")
            )
            assertEquals(
                "sharh",
                LocalDataSync.canonicalImportType(
                    "ش${mark}رح"
                )
            )
        }
        // Whitespace Cc stays a separator.
        assertEquals(
            "general girls",
            stripArabicDiacritics("general\tgirls")
        )
        for (raw in listOf(
            "حوالہ$supplementaryVs: کتاب",
            "حوال\u06C2: کتاب",
            "حوال\u06C0: کتاب",
            "حوال\u06C2$supplementaryVs: کتاب",
            "حوال\uFE20ہ: کتاب",
            "حوالہ: کتاب$supplementaryVs"
        )) {
            assertEquals(
                raw, "کتاب",
                LocalDataSync.boundedHawalaReference(raw)
            )
        }
    }

    // P3: natural both-forms with no both-word
    // (mixed / every-any gender / public-open
    // audience / ke liye) canonicalise, match
    // both audiences and reach the DAO fetch;
    // a content word keeps the form raw.
    @Test
    fun naturalBothMixedGenderKeLiye() = runBlocking {
        val forms = listOf(
            "mixed audience", "mixed gender",
            "every gender", "any gender",
            "public audience", "open audience",
            "both ke liye", "sab ke liye",
            "tamam ke liye", "سب کے لیے"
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
            "girls",
            LocalDataSync
                .canonicalImportAudience("every girl")
        )
        for (raw in listOf(
            "any teacher", "public knowledge",
            "open secret"
        )) {
            assertEquals(
                raw, raw,
                LocalDataSync
                    .canonicalImportAudience(raw)
            )
        }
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

    // P3: ordinal bracket pairs strip in
    // dedup, backslash/underscore/equals/pipe
    // separators and slash gaps strip, the
    // tilde family ranges in the parse, and
    // digit ~ / − combined ranges parse.
    @Test
    fun ordinalBracketsSeparatorsDigitRanges() {
        for (sep in listOf(
            "~", "\uFF5E", "\u301C", "\u2053",
            "\u223C"
        )) {
            assertEquals(
                sep, setOf(1, 2, 3),
                ordinalPairBookVolumeNumbers(
                    "part first${sep}third"
                )
            )
        }
        val plainList = books().bookDedupKey(
            BookEntry(
                title = "Bahar part first and second"
            )
        )
        val plainSingle = books().bookDedupKey(
            BookEntry(title = "Bahar part first")
        )
        val pairs = listOf(
            "\uFF3B" to "\uFF3D",
            "\uFF5B" to "\uFF5D",
            "\u3008" to "\u3009",
            "\u300A" to "\u300B",
            "\u300C" to "\u300D",
            "\u3014" to "\u3015",
            "\u2039" to "\u203A"
        )
        for ((open, close) in pairs) {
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
        for (title in listOf(
            "Bahar part first\\second",
            "Bahar part first_second",
            "Bahar part first=second",
            "Bahar part first|second"
        )) {
            assertEquals(
                title, plainList,
                books().bookDedupKey(
                    BookEntry(title = title)
                )
            )
        }
        assertEquals(
            plainSingle,
            books().bookDedupKey(
                BookEntry(title = "Bahar part/first")
            )
        )
        assertEquals(
            books().bookDedupKey(
                BookEntry(title = "Bahar first part")
            ),
            books().bookDedupKey(
                BookEntry(title = "Bahar first/part")
            )
        )
        // Digit combined ranges.
        assertEquals(
            setOf(3, 4, 5),
            combinedBookVolumeNumbers("جلد 3~5")
        )
        assertEquals(
            setOf(3, 4, 5),
            combinedBookVolumeNumbers("جلد 3\u22125")
        )
        assertEquals(
            setOf(3, 4, 5),
            combinedBookVolumeNumbers("3\uFF5E5 جلد")
        )
        assertEquals(
            setOf(3, 4, 5),
            titleCombinedBookVolumeNumbers(
                "کتاب جلد 3~5"
            )
        )
        assertNull(boundedBookVolumeNumber("جلد 3~5"))
        assertEquals(
            "جلد 3~5", normalizeBookVolume("جلد 3~5")
        )
        assertEquals(
            3, boundedBookVolumeNumber("جلد 3~3")
        )
        assertEquals(
            unsafeCombinedBookVolumeKey("جلد 3-5/7"),
            unsafeCombinedBookVolumeKey("جلد 3~5/7")
        )
        assertEquals(
            books().bookDedupKey(
                BookEntry(title = "Bahar jild 3-5")
            ),
            books().bookDedupKey(
                BookEntry(title = "Bahar jild 3~5")
            )
        )
    }

    // P3: hawala angle/corner/tortoise/single-
    // guillemet wraps and = / | / ~ separators.
    @Test
    fun hawalaBracketPairsAndSeparators() {
        val pairs = listOf(
            "\u3008" to "\u3009",
            "\u300A" to "\u300B",
            "\u300C" to "\u300D",
            "\u3014" to "\u3015",
            "\u2039" to "\u203A"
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
        }
        for (sep in listOf(
            "=", "|", "~",
            "\uFF1D", "\uFF5C", "\uFF5E"
        )) {
            assertEquals(
                sep, "کتاب",
                LocalDataSync.boundedHawalaReference(
                    "حوالہ $sep کتاب"
                )
            )
        }
        // Mismatched closer stays content.
        assertEquals(
            "کتاب]",
            LocalDataSync.boundedHawalaReference(
                "\u3008حوالہ: کتاب]"
            )
        )
    }

    // P3: العربية / Roman Urdu / رومن اردو /
    // پښتو / angrezi canonicalise on import
    // and config alike (ps stays import-only,
    // the picker holds ur/en/ar).
    @Test
    fun languageArabicRomanUrduPashtoAngrezi() {
        for ((raw, expected) in listOf(
            "العربية" to "ar",
            "العربية (Arabic)" to "ar",
            "Roman Urdu" to "ur",
            "رومن اردو" to "ur",
            "angrezi" to "en"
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
            "ps",
            LocalDataSync
                .canonicalImportLanguage("پښتو")
        )
        assertNull(canonicalConfigLanguage("پښتو"))
        assertEquals(
            listOf("ar", "ur", "en"),
            parseConfigLanguages(
                mapOf(
                    "languages" to listOf(
                        "العربية (Arabic)",
                        "Roman Urdu", "angrezi"
                    )
                )
            )
        )
    }

    // P3: Firestore string seconds, the
    // timestampValue wrap, and a >64-char
    // string stamp of leading/fraction zeros
    // parse like their numeric twins — a
    // future endsAt no longer reads expired.
    @Test
    fun firestoreStringSecondsTimestampValueLongStamp() {
        val futureSec = (now + day) / 1_000L
        val endObj = announcementJson("end_str_sec")
            .put(
                "endsAt",
                JSONObject()
                    .put("seconds", futureSec.toString())
                    .put("nanoseconds", "500000000")
            )
        endObj.remove("endAtMillis")
        assertEquals(
            futureSec * 1_000L + 500L,
            AnnouncementItem.fromJsonObject(endObj)
                ?.endAtMillis
        )
        assertEquals(
            futureSec * 1_000L,
            AnnouncementParser.parseTimestampMillis(
                mapOf(
                    "seconds" to futureSec.toString()
                ),
                0L
            )
        )
        val wrappedObj =
            announcementJson("end_wrapped")
                .put(
                    "endsAt",
                    JSONObject().put(
                        "timestampValue",
                        Instant.ofEpochMilli(
                            futureSec * 1_000L
                        ).toString()
                    )
                )
        wrappedObj.remove("endAtMillis")
        assertEquals(
            futureSec * 1_000L,
            AnnouncementItem.fromJsonObject(wrappedObj)
                ?.endAtMillis
        )
        assertEquals(
            futureSec * 1_000L,
            AnnouncementParser.parseTimestampMillis(
                mapOf(
                    "timestampValue" to
                        mapOf("seconds" to futureSec)
                ),
                0L
            )
        )
        // Malformed wrap still fails closed.
        assertEquals(
            0L,
            AnnouncementParser.parseTimestampMillis(
                mapOf("timestampValue" to "x"), 0L
            )
        )
        assertEquals(
            0L,
            AnnouncementParser.parseTimestampMillis(
                JSONObject().put("seconds", "x"), 0L
            )
        )
        val stamp = 1_767_225_600_000L
        assertEquals(
            stamp,
            AnnouncementParser.parseTimestampMillis(
                "0".repeat(80) + stamp, 0L
            )
        )
        assertEquals(
            stamp,
            AnnouncementParser.parseTimestampMillis(
                "0." + "0".repeat(80) +
                    "1767225600000e93",
                0L
            )
        )
    }

    // P3: a malformed history slot (missing
    // comma/colon, invalid escape) ranks 0 —
    // JSONArray throws whole on it, zero ids
    // — so 500 such slots never process
    // ahead of a genuine fresh slot.
    @Test
    fun malformedSlotRanksZero() {
        val entry = historyEntry("fresh_known", now)
            .toString()
        assertEquals(
            now,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    "[$entry]", now
                )
        )
        val malformed = listOf(
            // Missing comma before recordedAtMillis.
            "[{\"announcement\":{\"id\":\"fresh1\"," +
                "\"title\":\"T\",\"body\":\"B\"} " +
                "\"recordedAtMillis\":$now}]",
            // Missing colon.
            "[{\"announcement\":{\"id\":\"fresh1\"," +
                "\"title\":\"T\",\"body\":\"B\"}," +
                "\"recordedAtMillis\" $now}]",
            // Invalid escape in the title.
            "[{\"announcement\":{\"id\":\"fresh1\"," +
                "\"title\":\"T\\x\",\"body\":\"B\"}," +
                "\"recordedAtMillis\":$now}]",
            // Invalid unicode escape.
            "[{\"announcement\":{\"id\":\"fresh1\"," +
                "\"title\":\"T\\uZZZZ\"," +
                "\"body\":\"B\"}," +
                "\"recordedAtMillis\":$now}]",
            // Missing comma between entries.
            "[$entry $entry]",
            // Trailing comma.
            "[$entry,]"
        )
        for (raw in malformed) {
            assertEquals(
                raw.take(48), 0L,
                AnnouncementHistoryStore
                    .cheapHistorySlotRecency(raw, now)
            )
        }
        val stale = now - 30 * day
        val prefs = context.getSharedPreferences(
            "one_crore_announcement_history_prefs",
            Context.MODE_PRIVATE
        )
        val editor = prefs.edit()
        repeat(500) { i ->
            val staleEntries = (0 until 10).joinToString(
                ","
            ) { j ->
                historyEntry("stale_${i}_$j", stale)
                    .toString()
            }
            editor.putString(
                "history_items_a%03d".format(i),
                "[{\"announcement\":{\"id\":" +
                    "\"fresh_$i\",\"title\":\"T\"," +
                    "\"body\":\"B\"} " +
                    "\"recordedAtMillis\":$now}," +
                    staleEntries + "]"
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
        assertFalse("fresh_0" in ids)
    }

    // P4: the audience fetch bound raised to
    // 5,000 — a genuine older row behind
    // 1,100 newest false forms reaches the
    // exact judge (darja-scoped, shipped
    // largest darja is 362 rows).
    @Test
    fun audienceFetchBoundRaised() = runBlocking {
        assertEquals(
            5_000,
            BookRepository.AUDIENCE_DARJA_FETCH_LIMIT
        )
        val base = 1_767_225_600_000L
        val falseRows = (0 until 1_100).map { i ->
            LocalBookEntity(
                id = "false_$i", title = "کتاب",
                darja = "خاصہ اول",
                audience = "general knowledge",
                createdAtMillis = base - i * 1_000L
            )
        }
        val genuine = LocalBookEntity(
            id = "genuine_girls", title = "کتاب",
            darja = "خاصہ اول", audience = "girls",
            createdAtMillis = base - 2_000_000L
        )
        db.localBookDao().insertAll(falseRows + genuine)
        val fetched = db.localBookDao()
            .searchAudienceDarja(
                buildAudienceDarjaQuery(
                    "خاصہ اول", null, "girls",
                    listOf("girls", "طالبات"),
                    BookRepository
                        .AUDIENCE_DARJA_FETCH_LIMIT
                )
            )
        assertTrue(
            "genuine_girls" in fetched.map { it.id }
        )
        assertEquals(
            listOf("genuine_girls"),
            books().filterAudienceFetch(
                fetched,
                BookRepository.SmartFilters(
                    darjaLabel = "خاصہ اول",
                    audience = "girls"
                )
            ).map { it.id }
        )
    }

    // Starter v12 still imports whole:
    // qa 2,220 / notes 1,553 / books 4,260
    // (durood file: 136, verified statically —
    // it is not a bundled asset).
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
