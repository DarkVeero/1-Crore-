package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementFrequencyStore
import com.example.announcements.AnnouncementHistoryEntry
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementScheduleStore
import com.example.announcements.MilestoneAnnouncementManager
import com.example.announcements.boundedTrimmedTruncate
import com.example.announcements.firstNonBlankString
import com.example.announcements.isValidHttpUrlWithHost
import com.example.data.local.AppDatabase
import com.example.data.local.LocalBookEntity
import com.example.data.local.buildAudienceDarjaQuery
import com.example.data.local.ordinalBookVolumeNumber
import com.example.data.local.ordinalPairBookVolumeNumbers
import com.example.qa.BookRepository
import com.example.qa.LocalDataSync
import com.example.ui.components.AskHistoryStore
import com.example.ui.components.AskMode
import com.example.ui.components.isAllowedAskLink
import com.example.ui.components.safeAnnouncementImageLoader
import com.example.ui.components.trimLinkifiedUrl
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 43 Area C regression tests (written, not run
// here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound43Test {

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
            "one_crore_milestone_announcements_prefs",
            "one_crore_announcement_dispatch_retry",
            "ask_history_prefs",
            "round43_prefs"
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

    private fun item(
        id: String,
        start: Long = now - day,
        pending: Boolean = false
    ) = AnnouncementItem(
        id = id, title = "T$id", body = "B",
        startAtMillis = start, endAtMillis = now + day,
        updatedAtMillis = now - day,
        cloudPublished = !pending
    )

    // Girls audience: طالبہ/طالبات girls only,
    // طالب boys only; blank-audience keyword
    // fallback follows the same longest match.
    @Test
    fun girlsAudienceLongestMatch() {
        assertEquals(
            "girls", books().parseAudience("طالبہ کی کتاب")
        )
        assertEquals(
            "girls",
            books().parseAudience("طالبات خاصہ اول")
        )
        assertEquals(
            "boys", books().parseAudience("طالب کی کتاب")
        )
        assertEquals(
            "boys", books().parseAudience("للطالبین")
        )
        assertNull(books().parseAudience("مطالبہ"))
        assertEquals(
            "girls", books().parseAudience("female")
        )
        assertEquals(
            "boys", books().parseAudience("لڑکوں کے پیپر")
        )
        assertEquals(
            "girls", books().parseAudience("لڑکیوں کے پیپر")
        )
    }

    // Tombstone merge: legacy older, current newer;
    // the cap evicts legacy, never current.
    @Test
    fun tombstoneMergeKeepsCurrentPastCap() {
        val prefs = context.getSharedPreferences(
            "one_crore_announcement_history_prefs",
            Context.MODE_PRIVATE
        )
        fun jsonIds(prefix: String, count: Int): String {
            val arr = JSONArray()
            repeat(count) { arr.put("${prefix}_$it") }
            return arr.toString()
        }
        prefs.edit()
            .putString(
                "history_tombstones_u1",
                jsonIds("legacy", 150)
            )
            .putString(
                AnnouncementHistoryStore.tombstoneKey("u1"),
                jsonIds("current", 100)
            )
            .commit()
        val merged = AnnouncementHistoryStore
            .getTombstonedIds(context, "u1")
        assertEquals(200, merged.size)
        assertTrue("current_99" in merged)
        assertTrue("current_0" in merged)
        assertTrue("legacy_149" in merged)
        assertFalse("legacy_0" in merged)
        assertNull(
            prefs.getString("history_tombstones_u1", null)
        )
    }

    // Milestone + frequency legacy merges: a
    // write-first current slot never orphans the
    // legacy record.
    @Test
    fun milestoneAndFrequencyLegacyMerge() {
        val milestonePrefs = context.getSharedPreferences(
            "one_crore_milestone_announcements_prefs",
            Context.MODE_PRIVATE
        )
        milestonePrefs.edit()
            .putStringSet(
                MilestoneAnnouncementManager
                    .completedKey("u1"),
                setOf("milestone_100000")
            )
            .putStringSet(
                "completed_milestones_u1",
                setOf("milestone_1000000")
            )
            .commit()
        assertEquals(
            setOf("milestone_100000", "milestone_1000000"),
            MilestoneAnnouncementManager
                .getCompletedMilestoneIds(context, "u1")
        )

        val freqPrefs = context.getSharedPreferences(
            "one_crore_announcements_prefs",
            Context.MODE_PRIVATE
        )
        val announcement = item("freq1").copy(
            updatedAtMillis = now - day
        )
        freqPrefs.edit()
            .putString(
                AnnouncementFrequencyStore
                    .stateKey("u1", "freq1"),
                JSONObject()
                    .put("timestamps", JSONArray())
                    .toString()
            )
            .putString(
                "ann_state_u1_freq1",
                JSONObject()
                    .put("actedOn", true)
                    .put(
                        "actedOnVersionMillis",
                        now - day
                    )
                    .put(
                        "lastSeenVersionMillis",
                        now - day
                    )
                    .toString()
            )
            .commit()
        assertTrue(
            AnnouncementFrequencyStore.hasActedOnVersion(
                context, "u1", announcement
            )
        )
        assertNull(
            freqPrefs.getString("ann_state_u1_freq1", null)
        )
    }

    // History legacy merge: both slots present,
    // newest copy per id, merged list persists.
    @Test
    fun historyLegacyMergeBothSlots() {
        val prefs = context.getSharedPreferences(
            "one_crore_announcement_history_prefs",
            Context.MODE_PRIVATE
        )
        fun historyJson(
            vararg entries: Pair<String, Long>
        ): String {
            val arr = JSONArray()
            entries.forEach { (id, at) ->
                arr.put(
                    JSONObject()
                        .put(
                            "announcement",
                            item(id).toJsonObject()
                        )
                        .put("recordedAtMillis", at)
                        .put("status", "shown")
                )
            }
            return arr.toString()
        }
        prefs.edit()
            .putString(
                AnnouncementHistoryStore.historyKey("u1"),
                historyJson("new1" to now - 1_000L)
            )
            .putString(
                "history_items_u1",
                historyJson(
                    "old1" to now - 2_000L,
                    "new1" to now - 3_000L
                )
            )
            .commit()
        val history = AnnouncementHistoryStore
            .getHistoryNewestFirst(context, "u1")
        assertEquals(
            listOf("new1", "old1"),
            history.map { it.announcement.id }
        )
        assertEquals(now - 1_000L, history[0].recordedAtMillis)
        assertNull(prefs.getString("history_items_u1", null))
    }

    // Audience DAO: blank audience stored as NULL
    // still reaches the keyword stage; import
    // alias/type tables match the query side.
    @Test
    fun audienceDaoNullAndImportTables() = runBlocking {
        db.localBookDao().insertAll(
            listOf(
                LocalBookEntity(
                    id = "blank_girls", title = "Girls Book",
                    darja = "خاصہ اول", audience = null,
                    keywordsText = " خاصہ طالبات "
                ),
                LocalBookEntity(
                    id = "blank_boys", title = "Boys Book",
                    darja = "خاصہ اول", audience = null,
                    keywordsText = " خاصہ طلبہ "
                )
            )
        )
        val girls = db.localBookDao().searchAudienceDarja(
            buildAudienceDarjaQuery(
                "خاصہ اول", null, "girls",
                listOf("طالبات", "طالبہ", "لڑکیوں"),
                10
            )
        ).map { it.id }
        assertEquals(listOf("blank_girls"), girls)

        for (raw in listOf(
            "لڑکوں", "طلبہ", "بوائز", "talaba"
        )) {
            assertEquals(
                raw, "boys",
                LocalDataSync.canonicalImportAudience(raw)
            )
        }
        for (raw in listOf(
            "لڑکیوں", "طالبات", "گرلز", "talibat"
        )) {
            assertEquals(
                raw, "girls",
                LocalDataSync.canonicalImportAudience(raw)
            )
        }
        for (raw in listOf(
            "paper", "papers", "past paper",
            "past-paper", "پیپر"
        )) {
            assertEquals(
                raw, "past_paper",
                LocalDataSync.canonicalImportType(raw)
            )
        }
    }

    // Linkify: emoji before punctuation trims too,
    // balanced parens still keep their pair.
    @Test
    fun linkifyEmojiBeforePunctuation() {
        assertEquals(
            "https://example.com/x",
            trimLinkifiedUrl("https://example.com/x🔥.")
        )
        assertEquals(
            "https://example.com/x",
            trimLinkifiedUrl("https://example.com/x🔥)")
        )
        assertEquals(
            "https://example.com/x",
            trimLinkifiedUrl("https://example.com/x🔥**")
        )
        assertEquals(
            "https://example.com/x_(disambiguation)",
            trimLinkifiedUrl(
                "https://example.com/x_(disambiguation)🔥."
            )
        )
    }

    // Ask history: dedupe during the scan, so 20
    // copies never hide the distinct tail.
    @Test
    fun askHistoryDedupeDuringScan() {
        val prefs = context.getSharedPreferences(
            "ask_history_prefs", Context.MODE_PRIVATE
        )
        val lines = buildList {
            repeat(20) { add("Q\u0001wuzu") }
            add("B\u0001bahar")
            add("Q\u0001namaz")
        }
        prefs.edit()
            .putString("history_v2", lines.joinToString("\n"))
            .commit()
        val items = AskHistoryStore.load(context)
        assertEquals(3, items.size)
        assertEquals(AskMode.QUESTION, items[0].mode)
        assertEquals("bahar", items[1].query)
        assertEquals("namaz", items[2].query)
    }

    // Reserved IPv6: site-local, NAT64 embedded
    // private, Teredo, discard refused; public
    // IPv6 and trailing-dot DNS still pass.
    @Test
    fun reservedIpv6Refused() {
        for (bad in listOf(
            "https://[fec0::1]/x",
            "https://[64:ff9b::7f00:1]/x",
            "https://[64:ff9b::a00:1]/x",
            "https://[64:ff9b:1::1]/x",
            "https://[2001::1]/x",
            "https://[2001:db8::1]/x",
            "https://[100::1]/x",
            "https://[2002:7f00:1::]/x",
            "https://[5f00::1]/x"
        )) {
            assertFalse(bad, isValidHttpUrlWithHost(bad))
            assertFalse(bad, isAllowedAskLink(bad))
        }
        assertTrue(
            isValidHttpUrlWithHost(
                "https://[2606:4700:4700::1111]/x"
            )
        )
        assertTrue(
            isValidHttpUrlWithHost(
                "https://[64:ff9b::808:808]/x"
            )
        )
        assertTrue(
            isValidHttpUrlWithHost("https://example.com./x")
        )
    }

    // Preserve fingerprint (43A fix verified, not
    // redone): same length/head/tail, distinct
    // middle — both preserve, repeat short-circuits.
    @Test
    fun preserveFingerprintFullContent() {
        val prefs = context.getSharedPreferences(
            "round43_prefs", Context.MODE_PRIVATE
        )
        val head = "h".repeat(4_096)
        val tail = "t".repeat(4_096)
        prefs.preserveCorruptRaw("k", head + "AAAA" + tail)
        prefs.preserveCorruptRaw("k", head + "BBBB" + tail)
        val preserved = prefs.readPreservedCorruptRaw("k")
        assertNotNull(preserved)
        assertTrue(preserved!!.contains("AAAA"))
        assertTrue(preserved.contains("BBBB"))
    }

    // Scan-before-cap: pending past 500 survives
    // the cap and the stored-list read; history
    // save/merge keep the newest past 500.
    @Test
    fun scanBeforeCapPendingAndNewest() {
        val many = (0 until 600).map { i ->
            item(
                "cap_$i",
                // Pending sits LAST and oldest — only
                // the exemption can keep it.
                start = if (i == 599) {
                    now - 2 * day
                } else {
                    now - day + i
                },
                pending = i == 599
            )
        }
        val capped = AnnouncementScheduleStore
            .capStoredAnnouncements(many, 50, now)
        assertTrue(capped.any { it.id == "cap_599" })
        assertEquals(50, capped.size)

        // Stored list: pending at index 599 of 600.
        val prefs = context.getSharedPreferences(
            "one_crore_scheduled_announcements_prefs",
            Context.MODE_PRIVATE
        )
        val arr = JSONArray()
        many.forEach { arr.put(it.toJsonObject()) }
        prefs.edit()
            .putString("scheduled_announcement_items", arr.toString())
            .commit()
        val read = AnnouncementScheduleStore
            .getAllAnnouncements(context)
        assertTrue(read.any { it.id == "cap_599" })

        // History merge: newest local past 500.
        val local = (0 until 600).map { i ->
            AnnouncementHistoryEntry(
                announcement = item("hist_$i"),
                recordedAtMillis = now - 600_000L + i * 1_000L,
                status = AnnouncementHistoryStore.STATUS_SHOWN
            )
        }
        val merged = AnnouncementHistoryStore
            .mergeWithCloudAnnouncements(
                // Null cloud = offline refresh:
                // local entries stay (an empty
                // cloud list means the cloud
                // says every published entry is
                // gone, so merge drops them).
                local, null, emptySet(), now
            )
        assertEquals("hist_599", merged.first().announcement.id)
        assertEquals(100, merged.size)
    }

    // Padded-valid import: span-judged URL/id and
    // hawala; over-span still refused.
    @Test
    fun paddedValidImportSpanJudged() = runBlocking {
        val pad = " ".repeat(5_000)
        assertEquals(
            "https://example.com/x.json.gz",
            LocalDataSync.boundedDataUrl(
                pad + "https://example.com/x.json.gz" + pad
            )
        )
        assertEquals(
            "qa_1",
            LocalDataSync.boundedImportId(pad + "qa_1" + pad)
        )
        assertEquals(
            "",
            LocalDataSync.boundedDataUrl(
                "https://example.com/" + "x".repeat(3_000)
            )
        )
        assertNull(
            LocalDataSync.boundedImportId("x".repeat(300))
        )

        // Padded hawala keeps the durood row.
        val duroodJson = JSONObject().put(
            "durood",
            JSONArray().put(
                JSONObject()
                    .put("id", "d1")
                    .put("nameUr", "درود")
                    .put("arabicText", "نص")
                    .put(
                        "hawalaUr",
                        pad + "حوالہ: کتاب، ص 1" + pad
                    )
            )
        ).toString()
        val file = LocalDataSync.ManifestFile(
            url = "https://example.com/durood.json.gz",
            sha256 = "a".repeat(64), bytes = 100,
            version = 2
        )
        assertTrue(
            LocalDataSync.importDuroodData(
                db, duroodJson, file,
                allowZeroCounts = true
            )
        )
        assertNotNull(db.localQaDao().getById("d1"))
    }

    // One shared image loader for every card.
    @Test
    fun sharedImageLoaderSingleton() {
        assertSame(
            safeAnnouncementImageLoader(context),
            safeAnnouncementImageLoader(context)
        )
    }

    // Roman/English ordinal lists and separators;
    // darja guard preserved.
    @Test
    fun romanOrdinalLists() {
        assertEquals(
            setOf(1, 2),
            ordinalPairBookVolumeNumbers("jild awwal wa doum")
        )
        assertEquals(
            setOf(1, 2),
            ordinalPairBookVolumeNumbers(
                "part first and second"
            )
        )
        assertEquals(
            setOf(1, 2, 3),
            ordinalPairBookVolumeNumbers(
                "part first to third"
            )
        )
        assertEquals(
            2, ordinalBookVolumeNumber("part second")
        )
        assertTrue(
            ordinalPairBookVolumeNumbers(
                "aama awwal wa doum jild"
            ).isEmpty()
        )
        assertTrue(
            ordinalPairBookVolumeNumbers("aama first second")
                .isEmpty()
        )
    }

    // Write-path mega-trim: bounded before copy,
    // padded-valid and exact truncation preserved.
    @Test
    fun writePathMegaTrimBounded() {
        val pad = " ".repeat(100_000)
        assertEquals(
            "Title",
            boundedTrimmedTruncate(pad + "Title" + pad, 200)
        )
        assertEquals(
            "x".repeat(200),
            boundedTrimmedTruncate(
                pad + "x".repeat(5_000), 200
            )
        )
        assertEquals(
            "hello",
            firstNonBlankString(pad, pad + "hello" + pad)
        )
        val mega = item("mega1").copy(
            title = pad + "T".repeat(5_000),
            body = pad + "B".repeat(9_000),
            authorEmail = pad + "a@b.example" + pad
        )
        val json = mega.toJsonObject()
        assertEquals(200, json.getString("title").length)
        assertEquals(4_000, json.getString("body").length)
        assertEquals(
            "a@b.example", json.getString("authorEmail")
        )
        val map = mega.toFirestoreMap(now)
        assertEquals(200, (map["title"] as String).length)
        assertEquals(4_000, (map["body"] as String).length)
    }
}
