package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementFrequencyStore
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementScheduleStore
import com.example.announcements.MilestoneAnnouncementManager
import com.example.announcements.isValidHttpUrlWithHost
import com.example.data.local.AppDatabase
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.LocalDataSync
import com.example.qa.canonicalBookType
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

// Round 44 Area C regression tests (written, not run
// here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound44Test {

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

    // F1: 500 pending invalid-id entries cannot
    // crowd out the valid pending entry behind
    // them; an invalid newest copy falls back to
    // the older valid copy of the same id.
    @Test
    fun candidateSlotsNotCrowdedByInvalid() {
        val arr = JSONArray()
        repeat(500) { i ->
            arr.put(
                announcementJson(
                    "x".repeat(1_501) + i,
                    pending = true,
                    start = now
                )
            )
        }
        // Newest copy of dup1 is blank-titled and
        // blank-bodied; the older copy is valid.
        arr.put(
            announcementJson(
                "dup1", title = "", pending = true,
                updated = now
            ).put("body", "")
        )
        arr.put(
            announcementJson(
                "dup1", title = "Older valid",
                pending = true, updated = now - day
            )
        )
        arr.put(
            announcementJson(
                "valid_pending", pending = true,
                start = now - 2 * day
            )
        )
        val prefs = context.getSharedPreferences(
            "one_crore_scheduled_announcements_prefs",
            Context.MODE_PRIVATE
        )
        prefs.edit()
            .putString(
                "scheduled_announcement_items",
                arr.toString()
            )
            .commit()
        val read = AnnouncementScheduleStore
            .getAllAnnouncements(context)
        assertTrue(read.any { it.id == "valid_pending" })
        assertEquals(
            "Older valid",
            read.first { it.id == "dup1" }.title
        )
    }

    // F1 history: 500 newest invalid entries do
    // not hide the valid older entry.
    @Test
    fun historySlotsNotCrowdedByInvalid() {
        val arr = JSONArray()
        repeat(500) { i ->
            arr.put(
                JSONObject()
                    .put(
                        "announcement",
                        announcementJson(
                            "y".repeat(1_501) + i
                        )
                    )
                    .put("recordedAtMillis", now)
                    .put("status", "shown")
            )
        }
        arr.put(
            JSONObject()
                .put(
                    "announcement",
                    announcementJson("valid_old")
                )
                .put("recordedAtMillis", now - day)
                .put("status", "shown")
        )
        val prefs = context.getSharedPreferences(
            "one_crore_announcement_history_prefs",
            Context.MODE_PRIVATE
        )
        prefs.edit()
            .putString(
                AnnouncementHistoryStore.historyKey("u1"),
                arr.toString()
            )
            .commit()
        val history = AnnouncementHistoryStore
            .getHistoryNewestFirst(context, "u1")
        assertEquals(
            listOf("valid_old"),
            history.map { it.announcement.id }
        )
    }

    // F1 allKnown: duplicate + invalid entries
    // with raw Long.MAX stamps do not fill the
    // candidate window ahead of a valid id.
    @Test
    fun allKnownNotCrowdedByDuplicates() {
        val arr = JSONArray()
        repeat(500) {
            arr.put(
                JSONObject()
                    .put(
                        "announcement",
                        announcementJson("dup_known")
                    )
                    .put(
                        "recordedAtMillis",
                        Long.MAX_VALUE
                    )
                    .put("status", "shown")
            )
        }
        arr.put(
            JSONObject()
                .put(
                    "announcement",
                    announcementJson("valid_known")
                )
                .put("recordedAtMillis", now - day)
                .put("status", "shown")
        )
        val prefs = context.getSharedPreferences(
            "one_crore_announcement_history_prefs",
            Context.MODE_PRIVATE
        )
        prefs.edit()
            .putString(
                AnnouncementHistoryStore.historyKey("u1"),
                arr.toString()
            )
            .commit()
        val ids = AnnouncementHistoryStore
            .allKnownAnnouncementIds(context)
        assertTrue("dup_known" in ids)
        assertTrue("valid_known" in ids)
    }

    // F7 allKnown: slot priority is recency, not
    // alphabet — the recent last-alphabet slot is
    // read before the total id cap fills with
    // early-alphabet stale slots.
    @Test
    fun allKnownSlotPriorityIsRecency() {
        val prefs = context.getSharedPreferences(
            "one_crore_announcement_history_prefs",
            Context.MODE_PRIVATE
        )
        val editor = prefs.edit()
        repeat(26) { slot ->
            val arr = JSONArray()
            repeat(200) { i ->
                arr.put(
                    JSONObject()
                        .put(
                            "announcement",
                            announcementJson(
                                "stale_${slot}_$i"
                            )
                        )
                        .put(
                            "recordedAtMillis",
                            now - 30 * day
                        )
                        .put("status", "shown")
                )
            }
            editor.putString(
                "history_items_a%02d".format(slot),
                arr.toString()
            )
        }
        editor.putString(
            "history_items_zzz_recent",
            JSONArray().put(
                JSONObject()
                    .put(
                        "announcement",
                        announcementJson("recent_known")
                    )
                    .put("recordedAtMillis", now)
                    .put("status", "shown")
            ).toString()
        ).commit()
        val ids = AnnouncementHistoryStore
            .allKnownAnnouncementIds(context)
        assertTrue("recent_known" in ids)
        assertTrue(ids.size <= 5_000)
    }

    // F7 frequency: eviction priority is recency
    // across the whole key set — stale
    // late-alphabet records evict before fresher
    // early-alphabet ones past the old window.
    @Test
    fun frequencyEvictionPriorityIsRecency() {
        val prefs = context.getSharedPreferences(
            "one_crore_announcements_prefs",
            Context.MODE_PRIVATE
        )
        val editor = prefs.edit()
        repeat(2_000) { i ->
            editor.putString(
                AnnouncementFrequencyStore.stateKey(
                    "u1", "a%04d".format(i)
                ),
                JSONObject()
                    .put("lastShownAtMillis", now - day)
                    .toString()
            )
        }
        repeat(100) { i ->
            editor.putString(
                AnnouncementFrequencyStore.stateKey(
                    "u1", "z%04d".format(i)
                ),
                JSONObject()
                    .put(
                        "lastShownAtMillis",
                        now - 30 * day
                    )
                    .toString()
            )
        }
        editor.commit()
        AnnouncementFrequencyStore
            .pruneFrequencyRecords(context, "u1")
        val remaining = prefs.all.keys.filter {
            it.startsWith("ann_state_")
        }
        assertEquals(200, remaining.size)
        // Round 45 Area C: the 2_000 a-records all
        // share one staleness, so the deterministic
        // key tiebreak evicts a0000..a1799 (after
        // the 100 staler z-records) and the
        // survivors are a1800..a1999 — this test
        // asserted a0000 survived, which no
        // priority-true tiebreak can promise.
        assertTrue(
            AnnouncementFrequencyStore.stateKey(
                "u1", "a1800"
            ) in remaining
        )
        assertFalse(
            AnnouncementFrequencyStore.stateKey(
                "u1", "a1799"
            ) in remaining
        )
        assertFalse(
            AnnouncementFrequencyStore.stateKey(
                "u1", "z0000"
            ) in remaining
        )
    }

    // F2: generalised glued prefix reaches the
    // shipped row and the glued queries; the
    // suffix is judged (طالبان is not boys,
    // مطالبہ still never counts).
    @Test
    fun audienceGluedPrefixAndSuffix() {
        assertEquals(
            "girls", books().parseAudience("وللطالبات")
        )
        assertEquals(
            "girls", books().parseAudience("فللطالبات")
        )
        assertEquals(
            "girls", books().parseAudience("کالطالبات")
        )
        assertEquals(
            "boys", books().parseAudience("طالبین")
        )
        assertNull(books().parseAudience("طالبان"))
        assertNull(books().parseAudience("مطالبہ"))

        val shipped = BookEntry(
            id = "qb_1feNni9Qp1wUsg8zKE4qDmDkZNwfYa9XU",
            title = "شرح العربیۃالطالبین المستوی الخامس",
            type = "notes",
            audience = null
        )
        assertTrue(
            books().matchesFilters(
                shipped,
                BookRepository.SmartFilters(
                    audience = "boys"
                )
            )
        )
        assertFalse(
            books().matchesFilters(
                shipped,
                BookRepository.SmartFilters(
                    audience = "girls"
                )
            )
        )
    }

    // F3: one type table for query and import —
    // sharah/حل/hal canonicalise on import like
    // the query reads them.
    @Test
    fun importTypeSharesQueryTable() {
        assertEquals(
            "sharh",
            LocalDataSync.canonicalImportType("sharah")
        )
        assertEquals(
            "sharh",
            LocalDataSync.canonicalImportType("sharahs")
        )
        assertEquals(
            "guide",
            LocalDataSync.canonicalImportType("حل")
        )
        assertEquals(
            "guide",
            LocalDataSync.canonicalImportType("hal")
        )
        assertEquals(
            "guide",
            LocalDataSync.canonicalImportType("guides")
        )
        assertEquals(
            "book",
            LocalDataSync.canonicalImportType("books")
        )
        assertEquals(
            "past_paper",
            LocalDataSync.canonicalImportType("past-paper")
        )
        assertEquals("sharh", canonicalBookType("شرح"))
        assertEquals("notes", canonicalBookType("نوٹ"))
        // The type word never rides into bookTokens.
        assertTrue(
            books().parseSmartFilters("bahar hal", "guide")
                .bookTokens.none { it == "hal" }
        )
    }

    // F4: ordinal strip reads the same separators
    // as the parse; ninth/tenth are darja tokens.
    @Test
    fun ordinalStripSeparatorsAndDarjaTokens() {
        assertEquals(
            books().bookDedupKey(
                BookEntry(
                    title = "Bahar part first and second"
                )
            ),
            books().bookDedupKey(
                BookEntry(
                    title = "Bahar part first to second"
                )
            )
        )
        assertEquals(
            books().bookDedupKey(
                BookEntry(
                    title = "Bahar jild awwal wa doum"
                )
            ),
            books().bookDedupKey(
                BookEntry(
                    title = "Bahar jild awwal and doum"
                )
            )
        )
        assertTrue(
            books().parseSmartFilters(
                "ninth year notes", "notes"
            ).bookTokens.isEmpty()
        )
        assertTrue(
            books().parseSmartFilters(
                "tenth year notes", "notes"
            ).bookTokens.isEmpty()
        )
    }

    // F5: IPv6 hosts must be global unicast
    // 2000::/3 (documentation 3fff::/20 refused);
    // embedded-IPv4 public forms still stand.
    @Test
    fun ipv6GlobalUnicastOnly() {
        for (bad in listOf(
            "https://[3fff::1]/x",
            "https://[3fff:0fff::1]/x",
            "https://[4000::1]/x",
            "https://[200::1]/x",
            "https://[e000::1]/x",
            "https://[::ffff:7f00:1]/x"
        )) {
            assertFalse(bad, isValidHttpUrlWithHost(bad))
        }
        for (good in listOf(
            "https://[2606:4700:4700::1111]/x",
            "https://[2001:4860:4860::8888]/x",
            "https://[64:ff9b::808:808]/x",
            "https://[::ffff:808:808]/x"
        )) {
            assertTrue(good, isValidHttpUrlWithHost(good))
        }
    }

    // F6: both-corrupt milestone slots both
    // preserve aside before any overwrite.
    @Test
    fun milestoneBothCorruptPreserved() {
        val prefs = context.getSharedPreferences(
            "one_crore_milestone_announcements_prefs",
            Context.MODE_PRIVATE
        )
        val currentKey = MilestoneAnnouncementManager
            .completedKey("u1")
        prefs.edit()
            .putString(currentKey, "corrupt-current")
            .putString(
                "completed_milestones_u1",
                "corrupt-legacy"
            )
            .commit()
        assertTrue(
            MilestoneAnnouncementManager
                .getCompletedMilestoneIds(context, "u1")
                .isEmpty()
        )
        assertTrue(
            prefs.readPreservedCorruptRaw(currentKey)
                ?.contains("corrupt-current") == true
        )
        assertTrue(
            prefs.readPreservedCorruptRaw(
                "completed_milestones_u1"
            )?.contains("corrupt-legacy") == true
        )
    }

    // F8: hawala label spacing does not eat the
    // value allowance; an over-cap value still
    // refuses whole.
    @Test
    fun hawalaLabelPaddingSpanJudged() {
        val maxHawala = "x".repeat(4_096)
        assertEquals(
            maxHawala,
            LocalDataSync.boundedHawalaReference(
                "حوالہ:" + " ".repeat(50) + maxHawala
            )
        )
        assertEquals(
            maxHawala,
            LocalDataSync.boundedHawalaReference(
                "  حوالہ   :   " + maxHawala + "  "
            )
        )
        assertEquals(
            maxHawala,
            LocalDataSync.boundedHawalaReference(maxHawala)
        )
        assertNull(
            LocalDataSync.boundedHawalaReference(
                "حوالہ: " + "x".repeat(4_097)
            )
        )
        val rows = LocalDataSync.parseDuroodArray(
            JSONArray().put(
                JSONObject()
                    .put("id", "d1")
                    .put("nameUr", "درود")
                    .put("arabicText", "نص")
                    .put(
                        "hawalaUr",
                        "حوالہ:" + " ".repeat(50) +
                            maxHawala
                    )
            )
        )
        assertEquals(1, rows.size)
        assertEquals(maxHawala, rows[0].reference)
    }

    // Starter v14 still imports whole:
    // qa 2,220 / notes 1,553 / books 4,260.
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
