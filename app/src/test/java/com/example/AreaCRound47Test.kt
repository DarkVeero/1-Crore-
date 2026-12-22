package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementItem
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

// Round 47 Area C regression tests (written, not
// run here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound47Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val now = System.currentTimeMillis()
    private val day = 24L * 60L * 60L * 1000L

    // U+E0061 TAG LATIN SMALL LETTER A (Cf,
    // supplementary plane).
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
        title: String = "T"
    ): JSONObject = JSONObject()
        .put("announcement", announcementJson(id, title))
        .put("recordedAtMillis", recordedAt)
        .put("status", "shown")

    // P2: a stored endsAt/end_at in the past with
    // no endAtMillis reloads EXPIRED — the
    // synthetic MAX sentinel no longer shadows
    // the alias. No end alias at all stays
    // open-ended; a real endAtMillis keeps its
    // precedence over later aliases.
    @Test
    fun endAliasNoSyntheticMaxShadow() {
        val past = now - day
        for (key in listOf(
            "endsAt", "end_at", "ends_at",
            "expiresAt", "expireAt", "endAt"
        )) {
            val obj = announcementJson("end_alias")
                .put(key, past)
            obj.remove("endAtMillis")
            assertEquals(
                key, past,
                AnnouncementItem.fromJsonObject(obj)
                    ?.endAtMillis
            )
        }
        val openEnded = announcementJson("open")
        openEnded.remove("endAtMillis")
        assertEquals(
            Long.MAX_VALUE,
            AnnouncementItem.fromJsonObject(openEnded)
                ?.endAtMillis
        )
        // Real endAtMillis beats a later alias.
        val realMillis = announcementJson("real")
            .put("endsAt", past)
        assertEquals(
            now + day,
            AnnouncementItem.fromJsonObject(realMillis)
                ?.endAtMillis
        )
        // A malformed end alias fails closed,
        // never open-ended.
        val malformed = announcementJson("bad_end")
            .put("endsAt", "not-a-date")
        malformed.remove("endAtMillis")
        assertEquals(
            0L,
            AnnouncementItem.fromJsonObject(malformed)
                ?.endAtMillis
        )
    }

    // P2: supplementary-plane Cf (tag chars)
    // folds in the code-point loop — segment
    // judges and type import see the joined
    // word, exactly like U+200B.
    @Test
    fun supplementaryFormatControlFolds() {
        assertEquals(
            "محل",
            stripArabicDiacritics("م${tag}حل")
        )
        assertNull(books().requestedType("م${tag}حل"))
        assertNull(
            books().parseAudience("م${tag}طالبہ")
        )
        assertNull(
            books().parseAudience("طالب${tag}ان")
        )
        assertEquals(
            "girls",
            books().parseAudience("طالب${tag}ہ")
        )
        assertEquals(
            "sharh",
            LocalDataSync.canonicalImportType(
                "ش${tag}رح"
            )
        )
        assertEquals(
            "girls",
            LocalDataSync.canonicalImportAudience(
                "طالب${tag}ہ"
            )
        )
        // Supplementary non-Cf survives whole;
        // supplementary variation selector drops.
        assertEquals(
            "a\uD83D\uDE00b",
            stripArabicDiacritics("a\uD83D\uDE00b")
        )
        assertEquals(
            "ab",
            stripArabicDiacritics("a\uDB40\uDD00b")
        )
    }

    // P2: structural stamp scan skips leading
    // zeros — numeric 32 zeros, string 65+
    // zeros (past the token cap), escaped
    // zeros, frequency timestamps likewise.
    // Significant digits stay bounded.
    @Test
    fun structuralStampLeadingZeros() {
        val stale = now - 30 * day
        fun slot(rawEntry: String) =
            "[{\"announcement\":{\"id\":\"x\"," +
                "\"title\":\"T\"},$rawEntry}]"
        assertEquals(
            now,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    slot(
                        "\"recordedAtMillis\":" +
                            "0".repeat(32) + now
                    ),
                    now
                )
        )
        assertEquals(
            now,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    slot(
                        "\"recordedAtMillis\":\"" +
                            "0".repeat(65) + now + "\""
                    ),
                    now
                )
            )
        assertEquals(
            now,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    slot(
                        "\"recordedAtMillis\":\"" +
                            "\\u0030".repeat(65) +
                            now + "\""
                    ),
                    now
                )
            )
        // Last occurrence still wins, leading
        // zeros or not.
        assertEquals(
            stale,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    slot(
                        "\"recordedAtMillis\":$now," +
                            "\"recordedAtMillis\":" +
                            "0".repeat(32) + stale
                    ),
                    now
                )
            )
        // All zeros is 0; 40 significant digits
        // saturates (Round 53 F7), bounded to
        // now by the cheap judge.
        assertEquals(
            0L,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    slot(
                        "\"recordedAtMillis\":" +
                            "0".repeat(100)
                    ),
                    now
                )
            )
        assertEquals(
            now,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    slot(
                        "\"recordedAtMillis\":" +
                            "9".repeat(40)
                    ),
                    now
                )
            )
        // Frequency shape: timestamps array
        // elements and the scalar stamp alike.
        val stamps = OrderedIdListStore
            .boundedJsonFieldStampMax(
                "{\"timestamps\":[" +
                    "0".repeat(32) + now + ",\"" +
                    "0".repeat(65) + stale + "\"]," +
                    "\"lastShownAtMillis\":\"" +
                    "0".repeat(65) + now + "\"}",
                setOf("timestamps", "lastShownAtMillis"),
                fieldDepth = 1,
                maxScanChars = 10_000,
                arrayStampFields = setOf("timestamps")
            )
        assertEquals(now, stamps["timestamps"])
        assertEquals(now, stamps["lastShownAtMillis"])
    }

    // P2: allKnown partial-recent ranks by its
    // stamp against complete stamps — 2_500
    // complete stale slots (2 ids each, the
    // whole 5_000 cap) no longer bury a mega
    // partial slot carrying a fresh stamp.
    @Test
    fun allKnownPartialRanksByStamp() {
        assertEquals(
            listOf(
                "mega", "fresh_complete", "partial_mid",
                "stale_complete", "unknown1", "tomb1",
                "known_stale"
            ),
            AnnouncementHistoryStore.allKnownSlotOrder(
                listOf(
                    "stale_complete" to 100L,
                    "fresh_complete" to 1_000L
                ),
                listOf(
                    "partial_mid" to 500L,
                    "mega" to 2_000L
                ),
                listOf("unknown1"),
                listOf("tomb1"),
                listOf("known_stale")
            )
        )
        // Exact tie: complete proof first.
        assertEquals(
            listOf("complete", "partial"),
            AnnouncementHistoryStore.allKnownSlotOrder(
                listOf("complete" to 100L),
                listOf("partial" to 100L),
                emptyList(), emptyList(), emptyList()
            )
        )

        val prefs = context.getSharedPreferences(
            "one_crore_announcement_history_prefs",
            Context.MODE_PRIVATE
        )
        val stale = now - 30 * day
        fun staleSlot(index: Int): String {
            val idA = "stale_%04d_a".format(index)
            val idB = "stale_%04d_b".format(index)
            val base = JSONArray()
                .put(historyEntry(idA, stale))
                .put(historyEntry(idB, stale))
                .toString()
            return JSONArray()
                .put(
                    historyEntry(
                        idA, stale,
                        title = "x".repeat(
                            6_000 - base.length + 1
                        )
                    )
                )
                .put(historyEntry(idB, stale))
                .toString()
        }
        val editor = prefs.edit()
        repeat(2_500) { i ->
            editor.putString(
                "history_items_a%04d".format(i),
                staleSlot(i)
            )
        }
        // Mega partial slot: fresh entry first,
        // ~2M of stale tail behind it — its
        // fair allowance truncates the scan, the
        // fresh stamp is inside it.
        val megaBase = JSONArray()
            .put(historyEntry("fresh_known", now))
            .put(historyEntry("old_tail", stale))
            .toString()
        editor.putString(
            "history_items_zzz_mega",
            JSONArray()
                .put(historyEntry("fresh_known", now))
                .put(
                    historyEntry(
                        "old_tail", stale,
                        title = "y".repeat(
                            2_000_000 - megaBase.length + 1
                        )
                    )
                )
                .toString()
        )
        editor.commit()
        val ids = AnnouncementHistoryStore
            .allKnownAnnouncementIds(context)
        assertTrue("fresh_known" in ids)
        assertEquals(5_000, ids.size)
    }

    // P3: audience DAO token clause reaches
    // every canonical form matchesFilters
    // accepts — separator variants, student /
    // everybody compounds, natural both-forms,
    // boys/girls, stored synonym audiences.
    @Test
    fun audienceDaoCanonicalForms() = runBlocking {
        val rows = listOf(
            "general_girls_space" to "general girls",
            "general_girls_hyphen" to "general-girls",
            "general_girls_slash" to "general / girls",
            "student_girls" to "student/girls",
            "everybody_girls" to "everybody/girls",
            "both_students_only" to "both students only",
            "general_audience" to "general audience",
            "all_students" to "all students",
            "everyone_welcome" to "everyone welcome",
            "boys_girls" to "boys/girls",
            "girls_only" to "girls only",
            "urdu_girls" to "طالبات",
            "talibat_row" to "talibat"
        )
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
                        "طالبات", "طالبہ", "talibat",
                        "ladki"
                    ),
                    50
                )
            ).map { it.id }.toSet()
        assertEquals(rows.map { it.first }.toSet(), girls)

        // Round 48 Area C: the DAO fetch is
        // broader bounded (wildcard-sequence),
        // so طالب over-fetches the طالبات row;
        // the exact matchesFilters judge after
        // the fetch is what excludes it. Judge
        // the boys set end-to-end.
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
        for (id in listOf(
            "general_girls_space", "student_girls",
            "everybody_girls", "both_students_only",
            "general_audience", "all_students",
            "everyone_welcome", "boys_girls"
        )) {
            assertTrue(id, id in boys)
        }
        for (id in listOf(
            "girls_only", "urdu_girls", "talibat_row"
        )) {
            assertFalse(id, id in boys)
        }
    }

    // P3: natural both-forms canonicalise on
    // import and filter; filler alone and a
    // content word beside the both-word do not.
    @Test
    fun audienceNaturalBothForms() {
        for ((raw, expected) in listOf(
            "both students only" to "students",
            "general audience" to "general",
            "all students" to "students",
            "everyone welcome" to "students",
            "general girls" to "students",
            "general-girls" to "students",
            "general / girls" to "students",
            "student/girls" to "students",
            "everybody/girls" to "students",
            "students only" to "students",
            "open to all" to "students"
        )) {
            assertEquals(
                raw, expected,
                LocalDataSync
                    .canonicalImportAudience(raw)
            )
            val entry = BookEntry(
                id = "b", title = "کتاب",
                type = "book", audience = raw
            )
            for (aud in listOf("boys", "girls")) {
                assertTrue(
                    "$raw/$aud",
                    books().matchesFilters(
                        entry,
                        BookRepository.SmartFilters(
                            audience = aud
                        )
                    )
                )
            }
        }
        // Filler alone is no audience; a content
        // word keeps the raw form and filters out.
        assertEquals(
            "only",
            LocalDataSync.canonicalImportAudience(
                "only"
            )
        )
        assertEquals(
            "general knowledge",
            LocalDataSync.canonicalImportAudience(
                "general knowledge"
            )
        )
        assertFalse(
            books().matchesFilters(
                BookEntry(
                    id = "b", title = "کتاب",
                    type = "book",
                    audience = "general knowledge"
                ),
                BookRepository.SmartFilters(
                    audience = "boys"
                )
            )
        )
    }

    // P3: language region strips before the
    // alias judge, import and config alike.
    @Test
    fun languageRegionStrip() {
        for ((raw, expected) in listOf(
            "english-us" to "en",
            "urdu-pk" to "ur",
            "arabic-sa" to "ar",
            "english_us" to "en",
            "urdu_pk" to "ur",
            "arabic_sa" to "ar",
            "english-gb" to "en",
            "urdu-in" to "ur",
            "arabic-eg" to "ar",
            "en-us" to "en",
            "ur-pk" to "ur",
            "ar-sa" to "ar"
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
            LocalDataSync.canonicalImportLanguage(
                "pashto-af"
            )
        )
        assertEquals(
            "fa",
            LocalDataSync.canonicalImportLanguage(
                "persian-ir"
            )
        )
        assertEquals(
            "spanish",
            LocalDataSync.canonicalImportLanguage(
                "spanish-es"
            )
        )
        assertNull(canonicalConfigLanguage("pashto-af"))
        assertEquals(
            listOf("en", "ur", "ar"),
            parseConfigLanguages(
                mapOf(
                    "languages" to listOf(
                        "english-us", "urdu-pk",
                        "arabic-sa"
                    )
                )
            )
        )
    }

    // P3: ordinal minus variants are ranges;
    // bracketed ordinal lists strip in dedup.
    @Test
    fun ordinalMinusAndBrackets() {
        for (minus in listOf(
            "\u2212", "\u2010", "\u2011", "\u2012",
            "\u2015", "\uFE63", "\uFF0D"
        )) {
            assertEquals(
                minus, setOf(1, 2, 3),
                ordinalPairBookVolumeNumbers(
                    "part first${minus}third"
                )
            )
        }
        assertEquals(
            setOf(1, 3),
            ordinalPairBookVolumeNumbers(
                "part first/third"
            )
        )
        val plain = books().bookDedupKey(
            BookEntry(title = "Bahar part first and second")
        )
        for (title in listOf(
            "Bahar part [first and second]",
            "Bahar [first and second] part"
        )) {
            assertEquals(
                title, plain,
                books().bookDedupKey(
                    BookEntry(title = title)
                )
            )
        }
        assertEquals(
            books().bookDedupKey(
                BookEntry(title = "Bahar part first-third")
            ),
            books().bookDedupKey(
                BookEntry(
                    title = "Bahar part first\u2212third"
                )
            )
        )
        assertEquals(
            books().bookDedupKey(
                BookEntry(title = "Bahar part first")
            ),
            books().bookDedupKey(
                BookEntry(title = "Bahar part [first]")
            )
        )
    }

    // P3: hawala bracket grammar, semicolon
    // separator, raised repeat bound — a
    // max-length value survives every form;
    // possessive and mismatched content keeps.
    @Test
    fun hawalaBracketsSemicolonRepeat() {
        val maxHawala = "x".repeat(4_096)
        for (raw in listOf(
            "[حوالہ: $maxHawala]",
            "((حوالہ: $maxHawala))",
            "{حوالہ: $maxHawala}",
            "[حوالہ] $maxHawala",
            "((حوالہ) $maxHawala)",
            "حوالہ؛ $maxHawala",
            "حوالہ; $maxHawala",
            "حوالہ جات؛ $maxHawala",
            "حوالہ: ".repeat(4) + maxHawala,
            "حوالہ: ".repeat(8) + maxHawala
        )) {
            assertEquals(
                raw.take(24), maxHawala,
                LocalDataSync.boundedHawalaReference(raw)
            )
        }
        // Past the raised bound the label text is
        // value content and the cap rejects.
        assertNull(
            LocalDataSync.boundedHawalaReference(
                "حوالہ: ".repeat(9) + maxHawala
            )
        )
        assertEquals(
            "حوالہ کی کتاب",
            LocalDataSync.boundedHawalaReference(
                "حوالہ کی کتاب"
            )
        )
        assertEquals(
            "[کتاب]",
            LocalDataSync.boundedHawalaReference(
                "[کتاب]"
            )
        )
        // Mismatched closer is value content.
        assertEquals(
            "کتاب)",
            LocalDataSync.boundedHawalaReference(
                "[حوالہ: کتاب)"
            )
        )
        // Tag char inside the label folds.
        assertEquals(
            "کتاب",
            LocalDataSync.boundedHawalaReference(
                "حو${tag}الہ: کتاب"
            )
        )
    }

    // P3: glued plural pastpapers canonicalises
    // on import and asks the type on query.
    @Test
    fun pastpapersGluedPlural() {
        assertEquals(
            "past_paper",
            LocalDataSync.canonicalImportType(
                "pastpapers"
            )
        )
        assertEquals(
            "past_paper",
            LocalDataSync.canonicalImportType(
                "pastpaper"
            )
        )
        assertEquals(
            "past_paper",
            books().requestedType("pastpapers")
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
