package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementFrequencyStore
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementScheduleStore
import com.example.announcements.OrderedIdListStore
import com.example.announcements.isValidHttpUrlWithHost
import com.example.data.local.AppDatabase
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.LocalDataSync
import com.example.qa.containsArabicSegmentTrigger
import java.time.Instant
import java.util.Locale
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

// Round 45 Area C regression tests (written, not
// run here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound45Test {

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
        pending: Boolean = false,
        start: Long = now - day,
        updated: Long = now - day
    ): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("body", "B")
        .put("startAtMillis", start)
        .put("endAtMillis", now + day)
        .put("updatedAtMillis", updated)
        .put("cloudPublished", !pending)

    private fun historyEntry(
        id: String,
        recordedAt: Long
    ): JSONObject = JSONObject()
        .put("announcement", announcementJson(id))
        .put("recordedAtMillis", recordedAt)
        .put("status", "shown")

    // P2: no alphabet examined bound in allKnown —
    // a recent zzz slot behind 2_000 a-slots is
    // examined and ranked by recency.
    @Test
    fun allKnownNoAlphabetCrowd() {
        val prefs = context.getSharedPreferences(
            "one_crore_announcement_history_prefs",
            Context.MODE_PRIVATE
        )
        val editor = prefs.edit()
        repeat(2_000) { i ->
            editor.putString(
                "history_items_a%04d".format(i),
                JSONArray()
                    .put(
                        historyEntry(
                            "stale_$i", now - 30 * day
                        )
                    )
                    .toString()
            )
        }
        editor.putString(
            "history_items_zzz_recent",
            JSONArray()
                .put(historyEntry("recent_known", now))
                .toString()
        ).commit()
        val ids = AnnouncementHistoryStore
            .allKnownAnnouncementIds(context)
        assertTrue("recent_known" in ids)
        assertTrue(ids.size <= 5_000)
    }

    // P2: tombstone slots cannot fill the id cap
    // ahead of recent history.
    @Test
    fun allKnownRecentHistoryBeforeTombstones() {
        val prefs = context.getSharedPreferences(
            "one_crore_announcement_history_prefs",
            Context.MODE_PRIVATE
        )
        val editor = prefs.edit()
        repeat(30) { slot ->
            val arr = JSONArray()
            repeat(200) { i ->
                arr.put("tomb_${slot}_$i")
            }
            editor.putString(
                "history_tombstones_t%02d".format(slot),
                arr.toString()
            )
        }
        editor.putString(
            "history_items_zzz_recent",
            JSONArray()
                .put(historyEntry("recent_known", now))
                .toString()
        ).commit()
        val ids = AnnouncementHistoryStore
            .allKnownAnnouncementIds(context)
        assertTrue("recent_known" in ids)
        assertTrue(ids.size <= 5_000)
    }

    // P2: cheap slot recency is structural — a
    // title/nested fake never ranks, a string
    // stamp coerces, non-ASCII digits rank 0, an
    // overflowing stamp clamps instead of wrapping.
    @Test
    fun cheapSlotRecencyStructural() {
        val stale = now - 30 * day
        val titleFake = JSONArray().put(
            JSONObject()
                .put(
                    "announcement",
                    announcementJson(
                        "x1",
                        title = "\"recordedAtMillis\":$now"
                    )
                )
                .put("recordedAtMillis", stale)
                .put("status", "shown")
        ).toString()
        assertEquals(
            stale,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(titleFake, now)
        )
        val nestedFake = JSONArray().put(
            JSONObject()
                .put(
                    "announcement",
                    announcementJson("x2")
                        .put("recordedAtMillis", now)
                )
                .put("recordedAtMillis", stale)
                .put("status", "shown")
        ).toString()
        assertEquals(
            stale,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(nestedFake, now)
        )
        val stringStamp = JSONArray().put(
            JSONObject()
                .put(
                    "announcement",
                    announcementJson("x3")
                )
                .put("recordedAtMillis", now.toString())
                .put("status", "shown")
        ).toString()
        assertEquals(
            now,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(stringStamp, now)
        )
        val arabicDigits =
            "[{\"announcement\":{\"id\":\"x4\"," +
                "\"title\":\"T\"}," +
                "\"recordedAtMillis\":\"١٧٠٠٠٠٠٠٠٠٠٠٠\"," +
                "\"status\":\"shown\"}]"
        // Round 50/51: Nd digits fold in the
        // one stamp judge, Arabic-Indic too.
        assertEquals(
            1_700_000_000_000L,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(arabicDigits, now)
        )
        val overflow =
            "[{\"announcement\":{\"id\":\"x5\"," +
                "\"title\":\"T\"}," +
                "\"recordedAtMillis\":" +
                "9999999999999999999999999," +
                "\"status\":\"shown\"}]"
        assertEquals(
            now,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(overflow, now)
        )
    }

    // P2: no 5_000 head examined bound — a valid
    // pending/history/allKnown entry at index
    // 5_000 behind 5_000 invalid ones is read.
    @Test
    fun examinedHeadBoundGone() {
        val scheduleArr = JSONArray()
        repeat(5_000) { i ->
            scheduleArr.put(
                announcementJson(
                    "a/b$i", pending = true, start = now
                )
            )
        }
        scheduleArr.put(
            announcementJson(
                "valid_pending_5000",
                pending = true, start = now - day
            )
        )
        context.getSharedPreferences(
            "one_crore_scheduled_announcements_prefs",
            Context.MODE_PRIVATE
        ).edit()
            .putString(
                "scheduled_announcement_items",
                scheduleArr.toString()
            )
            .commit()
        assertTrue(
            AnnouncementScheduleStore
                .getAllAnnouncements(context)
                .any { it.id == "valid_pending_5000" }
        )

        val historyArr = JSONArray()
        repeat(5_000) { i ->
            historyArr.put(
                JSONObject()
                    .put(
                        "announcement",
                        announcementJson("a/b$i")
                    )
                    .put("recordedAtMillis", now)
                    .put("status", "shown")
            )
        }
        historyArr.put(
            historyEntry("valid_history_5000", now - day)
        )
        context.getSharedPreferences(
            "one_crore_announcement_history_prefs",
            Context.MODE_PRIVATE
        ).edit()
            .putString(
                AnnouncementHistoryStore.historyKey("u1"),
                historyArr.toString()
            )
            .commit()
        assertEquals(
            listOf("valid_history_5000"),
            AnnouncementHistoryStore
                .getHistoryNewestFirst(context, "u1")
                .map { it.announcement.id }
        )
        assertTrue(
            "valid_history_5000" in
                AnnouncementHistoryStore
                    .allKnownAnnouncementIds(context)
        )
    }

    // P2: حل segment-judges — حلال/محل never parse
    // guide; a standalone حل does; the shipped
    // حلال book passes its own query's filters.
    @Test
    fun halSegmentTrigger() {
        assertNull(
            books().requestedType("رزق حلال اور سود")
        )
        assertNull(books().requestedType("حلال کتاب"))
        assertEquals(
            "notes",
            books().requestedType("محل کے نوٹس")
        )
        assertEquals(
            "guide",
            books().requestedType("بہار شریعت حل")
        )
        assertEquals("guide", books().requestedType("الحل"))
        assertFalse(
            containsArabicSegmentTrigger("حلال", "حل")
        )
        assertFalse(
            containsArabicSegmentTrigger("محل", "حل")
        )
        assertTrue(
            containsArabicSegmentTrigger("حل", "حل")
        )
        val query = "رزق حلال اور سود"
        val filters = books().parseSmartFilters(
            query, books().requestedType(query)
        )
        assertTrue(
            books().matchesFilters(
                BookEntry(
                    id = "b1",
                    title = "رزق حلال اور سود",
                    type = "book",
                    keywords = listOf("رزق", "حلال", "سود")
                ),
                filters
            )
        )
    }

    // P3: a valid mega frequency record ranks by
    // its bounded stamp scan (fresh survives), and
    // a stale mega evicted by the cap is preserved
    // aside, never silently lost.
    @Test
    fun frequencyMegaValidHonest() {
        val prefs = context.getSharedPreferences(
            "one_crore_announcements_prefs",
            Context.MODE_PRIVATE
        )
        val editor = prefs.edit()
        repeat(250) { i ->
            editor.putString(
                AnnouncementFrequencyStore.stateKey(
                    "u1", "s%04d".format(i)
                ),
                JSONObject()
                    .put(
                        "lastShownAtMillis",
                        now - 30 * day
                    )
                    .toString()
            )
        }
        val megaKey = AnnouncementFrequencyStore
            .stateKey("u1", "mega_fresh")
        editor.putString(
            megaKey,
            JSONObject()
                .put("pad", "x".repeat(9_000))
                .put("lastShownAtMillis", now)
                .toString()
        ).commit()
        AnnouncementFrequencyStore
            .pruneFrequencyRecords(context, "u1")
        assertTrue(prefs.contains(megaKey))
        assertEquals(
            200,
            prefs.all.keys.count {
                it.startsWith("ann_state_") &&
                    "#corrupt_raw" !in it
            }
        )

        prefs.edit().clear().commit()
        val editor2 = prefs.edit()
        repeat(250) { i ->
            editor2.putString(
                AnnouncementFrequencyStore.stateKey(
                    "u1", "f%04d".format(i)
                ),
                JSONObject()
                    .put("lastShownAtMillis", now)
                    .toString()
            )
        }
        val staleMegaKey = AnnouncementFrequencyStore
            .stateKey("u1", "mega_stale")
        editor2.putString(
            staleMegaKey,
            JSONObject()
                .put("pad", "y".repeat(9_000))
                .put(
                    "lastShownAtMillis", now - 30 * day
                )
                .toString()
        ).commit()
        AnnouncementFrequencyStore
            .pruneFrequencyRecords(context, "u1")
        assertFalse(prefs.contains(staleMegaKey))
        assertTrue(
            prefs.readPreservedCorruptRaw(
                staleMegaKey
            ) != null
        )
    }

    // P3: audience import judges by the query
    // parse; both-genders canonicalises; a stored
    // non-canonical audience passes matchesFilters.
    @Test
    fun audienceImportUsesQueryParse() {
        assertEquals(
            "girls",
            LocalDataSync.canonicalImportAudience(
                "طَالِبَات"
            )
        )
        assertEquals(
            "girls",
            LocalDataSync.canonicalImportAudience(
                "وللطالبات"
            )
        )
        assertEquals(
            "boys",
            LocalDataSync.canonicalImportAudience(
                "طالبین"
            )
        )
        assertEquals(
            "students",
            LocalDataSync.canonicalImportAudience(
                "boys/girls"
            )
        )
        assertEquals(
            "students",
            LocalDataSync.canonicalImportAudience("both")
        )
        assertEquals(
            "boys",
            LocalDataSync.canonicalImportAudience(
                "طالبعلم"
            )
        )
        val girlsBook = BookEntry(
            id = "g1", title = "کتاب", type = "book",
            audience = "وللطالبات"
        )
        assertTrue(
            books().matchesFilters(
                girlsBook,
                BookRepository.SmartFilters(
                    audience = "girls"
                )
            )
        )
        assertFalse(
            books().matchesFilters(
                girlsBook,
                BookRepository.SmartFilters(
                    audience = "boys"
                )
            )
        )
        val bothBook = BookEntry(
            id = "b1", title = "کتاب", type = "book",
            audience = "both"
        )
        assertTrue(
            books().matchesFilters(
                bothBook,
                BookRepository.SmartFilters(
                    audience = "boys"
                )
            )
        )
        assertTrue(
            books().matchesFilters(
                bothBook,
                BookRepository.SmartFilters(
                    audience = "girls"
                )
            )
        )
    }

    // P3: audience segment residuals — whole-word
    // ال endings refuse, طالبعلم is boys, invisible
    // format controls cannot split a segment.
    @Test
    fun audienceSegmentResiduals() {
        assertNull(books().parseAudience("مثالطالبات"))
        assertNull(books().parseAudience("حلالطالب"))
        assertEquals(
            "boys", books().parseAudience("طالبعلم")
        )
        assertEquals(
            "boys",
            books().parseAudience("العربیۃالطالبین")
        )
        assertNull(
            books().parseAudience("م\u2060طالبہ")
        )
        assertNull(
            books().parseAudience("طالب\u2060ان")
        )
        assertNull(
            books().parseAudience("م\uFEFFطالبہ")
        )
        assertNull(
            books().parseAudience("طالب\u00ADان")
        )
        assertNull(
            books().parseAudience("م\u061Cطالبہ")
        )
    }

    // P3: type import collapses separators, strips
    // punctuation, lowercases in Locale.ROOT.
    @Test
    fun typeImportSeparatorLocale() {
        assertEquals(
            "past_paper",
            LocalDataSync.canonicalImportType(
                "past  paper"
            )
        )
        assertEquals(
            "past_paper",
            LocalDataSync.canonicalImportType(
                "past\tpaper"
            )
        )
        assertEquals(
            "sharh",
            LocalDataSync.canonicalImportType("(sharh)")
        )
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr"))
            assertEquals(
                "guide",
                LocalDataSync.canonicalImportType("GUIDE")
            )
        } finally {
            Locale.setDefault(previous)
        }
    }

    // P3: ordinal strip reads punctuation
    // separators like the parse.
    @Test
    fun ordinalStripPunctuation() {
        val plain = books().bookDedupKey(
            BookEntry(title = "Bahar part first and second")
        )
        for (title in listOf(
            "Bahar part first, second",
            "Bahar part first & second",
            "Bahar part: first and second",
            "Bahar first, second part"
        )) {
            assertEquals(
                title, plain,
                books().bookDedupKey(
                    BookEntry(title = title)
                )
            )
        }
    }

    // P3: hawala label variants recognised bounded;
    // a glued label-like word stays content.
    @Test
    fun hawalaLabelVariants() {
        val maxHawala = "x".repeat(4_096)
        assertEquals(
            maxHawala,
            LocalDataSync.boundedHawalaReference(
                "حَوَالَہ: " + maxHawala
            )
        )
        assertEquals(
            maxHawala,
            LocalDataSync.boundedHawalaReference(
                "حوالہ " + maxHawala
            )
        )
        assertEquals(
            maxHawala,
            LocalDataSync.boundedHawalaReference(
                "حوالہ\u00A0:\u00A0" + maxHawala
            )
        )
        assertEquals(
            maxHawala,
            LocalDataSync.boundedHawalaReference(
                "حوالہ\u200C: " + maxHawala
            )
        )
        assertEquals(
            "حوالہجات کی کتاب",
            LocalDataSync.boundedHawalaReference(
                "حوالہجات کی کتاب"
            )
        )
        assertEquals(
            "",
            LocalDataSync.boundedHawalaReference("حوالہ:")
        )
        assertNull(
            LocalDataSync.boundedHawalaReference(
                "حوالہ " + "x".repeat(4_097)
            )
        )
    }

    // P3: ISO candidate stamps rank like the
    // parser — a newer ISO copy beats an older
    // millis copy of the same id.
    @Test
    fun isoCandidateStampRanks() {
        val isoMillis = (now / day) * day
        val iso = Instant.ofEpochMilli(isoMillis)
            .toString()
        assertEquals(
            isoMillis,
            OrderedIdListStore.candidateStampMillis(
                JSONObject().put("updatedAt", iso),
                "updatedAt", "updatedAtMillis"
            )
        )
        val arr = JSONArray()
            .put(
                announcementJson(
                    "iso_dup", title = "Old millis",
                    updated = isoMillis - 2 * day
                )
            )
            .put(
                announcementJson(
                    "iso_dup", title = "New ISO",
                    updated = isoMillis - 2 * day
                )
                    .put("updatedAt", iso)
                    .put("startAt", iso)
            )
        context.getSharedPreferences(
            "one_crore_scheduled_announcements_prefs",
            Context.MODE_PRIVATE
        ).edit()
            .putString(
                "scheduled_announcement_items",
                arr.toString()
            )
            .commit()
        assertEquals(
            "New ISO",
            AnnouncementScheduleStore
                .getAllAnnouncements(context)
                .first { it.id == "iso_dup" }.title
        )
    }

    // P3: embedded special-purpose IPv4 (AS112 /
    // AMT / direct-delegation AS112) refused in
    // every IPv6 embedding and directly.
    @Test
    fun ipv6EmbeddedSpecialIpv4() {
        for (bad in listOf(
            "https://192.31.196.1/x",
            "https://192.52.193.1/x",
            "https://192.175.48.1/x",
            // NAT64 64:ff9b::192.31.196.1
            "https://[64:ff9b::c01f:c401]/x",
            // mapped ::ffff:192.52.193.1
            "https://[::ffff:c034:c101]/x",
            // 6to4 2002:192.175.48.1::
            "https://[2002:c0af:3001::1]/x",
            // translated ::ffff:0:192.31.196.1
            "https://[::ffff:0:c01f:c401]/x"
        )) {
            assertFalse(bad, isValidHttpUrlWithHost(bad))
        }
        assertTrue(
            isValidHttpUrlWithHost(
                "https://192.31.197.1/x"
            )
        )
        assertTrue(
            isValidHttpUrlWithHost(
                "https://[64:ff9b::808:808]/x"
            )
        )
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
