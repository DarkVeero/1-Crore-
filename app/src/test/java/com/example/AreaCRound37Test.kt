package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementFrequencyStore
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementParser
import com.example.announcements.AnnouncementScheduleStore
import com.example.announcements.AnnouncementScheduledDispatcher
import com.example.announcements.MilestoneAnnouncementManager
import com.example.announcements.fcmRetractAnnouncementId
import com.example.data.local.AppDatabase
import com.example.data.local.LocalBookEntity
import com.example.data.local.LocalQaEntity
import com.example.data.local.combinedBookVolumeNumbers
import com.example.data.local.expandKeywordsNorm
import com.example.data.local.isCombinedLikeBookVolume
import com.example.data.local.keywordsFromJson
import com.example.data.local.keywordsToJson
import com.example.data.local.normalizeBookVolume
import com.example.data.local.normalizeKeywords
import com.example.data.local.titleCombinedBookVolumeNumbers
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.QaEntry
import com.example.qa.QaRepository
import com.example.ui.components.AskHistoryStore
import com.example.ui.components.AskMode
import com.example.ui.components.buildLinkifiedAnnouncementBody
import com.example.ui.components.trimLinkifiedUrl
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 37 Area C regression tests (written, not run
// here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound37Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(
            context, AppDatabase::class.java
        ).allowMainThreadQueries().build()
        listOf(
            "one_crore_scheduled_announcements_prefs",
            "one_crore_announcement_history_prefs",
            "one_crore_announcements_prefs",
            "one_crore_milestone_announcements_prefs",
            "one_crore_announcement_dispatch_retry",
            "ask_history_prefs"
        ).forEach { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE)
                .edit().clear().commit()
        }
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun pendingItem(id: String, now: Long) =
        AnnouncementItem(
            id = id,
            title = "Title $id",
            body = "Body $id",
            startAtMillis = now - 1_000L,
            endAtMillis = now + 86_400_000L,
            cloudPublished = false
        )

    // F1: 51+ pending items survive the read (and the
    // next read-modify-write), not just the write.
    @Test
    fun scheduleReadKeepsAllPending() {
        val now = System.currentTimeMillis()
        repeat(55) { i ->
            AnnouncementScheduleStore.saveAnnouncement(
                context, pendingItem("pend$i", now)
            )
        }
        assertEquals(
            55,
            AnnouncementScheduleStore
                .getAllAnnouncements(context).size
        )
        // A read-modify-write must not persist a capped
        // list that drops the pending tail.
        AnnouncementScheduleStore.saveAnnouncement(
            context, pendingItem("pend55", now)
        )
        val all = AnnouncementScheduleStore
            .getAllAnnouncements(context)
        assertEquals(56, all.size)
        assertTrue(all.any { it.id == "pend0" })
        assertTrue(all.any { it.id == "pend55" })
    }

    // F2: corrupt frequency slots preserve aside;
    // timestamps cap/distinct/clamp on read; future
    // version stamps do not suppress forever; prune
    // is per-account and preserves corrupt evictees.
    @Test
    fun frequencyCorruptPreservedAndBounded() {
        val now = System.currentTimeMillis()
        val prefs = context.getSharedPreferences(
            "one_crore_announcements_prefs", Context.MODE_PRIVATE
        )
        // Corrupt per-announcement slot.
        prefs.edit()
            .putString("ann_state_u1_ann1", "not json")
            .commit()
        assertTrue(
            AnnouncementFrequencyStore
                .getAnnouncementShownTimestamps(
                    context, "u1", "ann1"
                ).isEmpty()
        )
        assertTrue(
            "ann_state_u1_ann1#corrupt_raw" in prefs.all.keys
        )
        // The next write overwrites only the slot.
        AnnouncementFrequencyStore.markDismissed(
            context, "u1", "ann1", nowMillis = now
        )
        assertTrue(
            "ann_state_u1_ann1#corrupt_raw" in prefs.all.keys
        )

        // Unbounded/duplicate/future timestamps bound
        // on read: distinct, capped, clamped to now.
        val stamps = JSONArray()
        repeat(30) { i -> stamps.put(now + 86_400_000L + i) }
        repeat(40) { stamps.put(now - 1_000L) }
        repeat(40) { i -> stamps.put(now - 2_000L - i) }
        prefs.edit().putString(
            "ann_state_u1_ann2",
            JSONObject().put("timestamps", stamps).toString()
        ).commit()
        val read = AnnouncementFrequencyStore
            .getAnnouncementShownTimestamps(context, "u1", "ann2")
        assertTrue(read.size <= 50)
        assertEquals(read.distinct(), read)
        // Future stamps clamp to the READ-time now
        // (after the captured `now`); still far below
        // the stored now+1day stamps.
        assertTrue(
            read.all { it <= System.currentTimeMillis() }
        )
        assertTrue(read.all { it < now + 86_400_000L })

        // A far-future lastSeen version stamp does not
        // suppress a show-once announcement forever.
        val item = AnnouncementItem(
            id = "ann3",
            title = "T",
            body = "B",
            startAtMillis = now - 3_600_000L,
            endAtMillis = now + 86_400_000L,
            showOnce = true,
            updatedAtMillis = now - 7_200_000L
        )
        prefs.edit().putString(
            "ann_state_u1_ann3",
            JSONObject()
                .put(
                    "lastSeenVersionMillis",
                    now + 365L * 86_400_000L
                )
                .put("actedOn", true)
                .put(
                    "actedOnVersionMillis",
                    now + 365L * 86_400_000L
                )
                .toString()
        ).commit()
        assertFalse(
            AnnouncementFrequencyStore.hasShownVersion(
                context, "u1", item
            )
        )
        assertFalse(
            AnnouncementFrequencyStore.hasActedOnVersion(
                context, "u1", item
            )
        )

        // Prune: per-account cap, other account kept,
        // corrupt evictee preserved. Records live
        // under the segmented v2 keys since Round 42
        // — prune judges those, so the fixture writes
        // those (legacy keys only read-migrate).
        val editor = prefs.edit()
        repeat(205) { i ->
            editor.putString(
                AnnouncementFrequencyStore
                    .stateKey("userA", "ann$i"),
                JSONObject()
                    .put("lastShownAtMillis", now - 10_000L + i)
                    .toString()
            )
        }
        val corruptKey = AnnouncementFrequencyStore
            .stateKey("userA", "corrupt")
        editor.putString(corruptKey, "junk")
        val keepKey = AnnouncementFrequencyStore
            .stateKey("userB", "keep")
        editor.putString(
            keepKey,
            JSONObject()
                .put("lastSeenVersionMillis", now - 1_000L)
                .toString()
        )
        editor.commit()
        AnnouncementFrequencyStore.pruneFrequencyRecords(
            context, "userA"
        )
        val ownPrefix = "ann_state_v2_" +
            AnnouncementFrequencyStore
                .userKeySegment("userA") + "_"
        val ownKeys = prefs.all.keys.filter {
            it.startsWith(ownPrefix) &&
                "#corrupt_raw" !in it
        }
        assertTrue(ownKeys.size <= 200)
        assertTrue(keepKey in prefs.all.keys)
        assertTrue(
            "$corruptKey#corrupt_raw" in prefs.all.keys
        )
    }

    // F3: preserved corrupt history keys are never
    // scanned as sources and never nest deeper.
    @Test
    fun historyPreservedKeysNotScanned() {
        val prefs = context.getSharedPreferences(
            "one_crore_announcement_history_prefs",
            Context.MODE_PRIVATE
        )
        val entry = JSONObject()
            .put(
                "announcement",
                JSONObject()
                    .put("id", "real1")
                    .put("title", "T")
                    .put("body", "B")
            )
            .put("recordedAtMillis", 1L)
            .put("status", "shown")
        prefs.edit()
            .putString(
                "history_items_u1",
                JSONArray().put(entry).toString()
            )
            .putString(
                "history_items_u1#corrupt_raw", "not json"
            )
            .putString(
                "history_tombstones_u1#corrupt_raw",
                JSONArray().put("ghost1").toString()
            )
            .commit()
        val ids = AnnouncementHistoryStore
            .allKnownAnnouncementIds(context)
        assertTrue("real1" in ids)
        assertFalse("ghost1" in ids)
        assertFalse(
            prefs.all.keys.any {
                "#corrupt_raw#corrupt_raw" in it
            }
        )
    }

    // F4: one id bound (1500) at parse/retract; guard
    // stores hold ids past the old 512 entry cap.
    @Test
    fun announcementIdBoundUniform() {
        val data = mapOf<String, Any?>(
            "title" to "T", "body" to "B"
        )
        assertNotNull(
            AnnouncementParser.parseAnnouncementDocument(
                "a".repeat(1_500), data
            )
        )
        assertNull(
            AnnouncementParser.parseAnnouncementDocument(
                "a".repeat(1_501), data
            )
        )
        // Round 40 Area C (NEW6): an invalid primary
        // alias does not reject the FCM parse — it
        // falls through to the deterministic push_
        // mint, so the over-bound id itself never
        // lands in any store.
        val fcmOverBound = AnnouncementParser
            .parseFromFcmData(
                null, null, null,
                mapOf(
                    "announcementId" to "a".repeat(1_501),
                    "title" to "T", "body" to "B"
                )
            )
        assertNotNull(fcmOverBound)
        assertTrue(fcmOverBound!!.id.startsWith("push_"))
        assertTrue(fcmOverBound.id.length <= 1_500)
        assertEquals(
            "",
            fcmRetractAnnouncementId(
                mapOf("announcementId" to "a".repeat(1_501))
            )
        )

        // A 600-char id tombstones (bare + versioned),
        // queues a pending delete and marks dispatched.
        val longId = "b".repeat(600)
        AnnouncementHistoryStore.removeAnnouncementById(
            context, "u1", longId
        )
        assertTrue(
            AnnouncementHistoryStore.isTombstoned(
                context, "u1", longId, 0L
            )
        )
        val colonId = "a:".repeat(300)
        AnnouncementHistoryStore.removeAnnouncementById(
            context, "u1", colonId,
            expiryVersionMillis = 123L, isExpiryPurge = true
        )
        assertTrue(
            AnnouncementHistoryStore.isTombstoned(
                context, "u1", colonId, 123L
            )
        )
        assertFalse(
            AnnouncementHistoryStore.isTombstoned(
                context, "u1", colonId, 124L
            )
        )
        AnnouncementScheduleStore.addPendingDelete(
            context, longId, "u1"
        )
        assertTrue(
            longId in AnnouncementScheduleStore
                .getPendingDeletes(context)
        )
        AnnouncementScheduleStore.markPushDispatched(
            context, longId, 5L
        )
        assertTrue(
            AnnouncementScheduleStore.wasPushDispatched(
                context, longId, 5L
            )
        )
    }

    // F5: reversed combined forms extract like
    // word-first at query/title/field/dedup.
    @Test
    fun reversedCombinedExtracts() {
        val books = BookRepository(context, db)
        assertEquals(3, books.requestedVolume("3/3 jild"))
        assertEquals(3, books.requestedVolume("3-3 جلد"))
        assertEquals(
            3, books.firstVolumesCount("pehli 3/3 jild")
        )
        assertNull(books.requestedVolume("3/4 jild"))
        assertEquals(
            3,
            books.volumeNumber(
                BookEntry(title = "کتاب 3/3 جلد")
            )
        )
        assertEquals(
            books.bookDedupKey(
                BookEntry(title = "کتاب 3/3 جلد")
            ),
            books.bookDedupKey(
                BookEntry(title = "کتاب جلد 3")
            )
        )
        assertEquals(
            books.bookDedupKey(
                BookEntry(title = "کتاب 3-5/7 جلد")
            ),
            books.bookDedupKey(
                BookEntry(title = "کتاب جلد 3-5/7")
            )
        )
        assertEquals(
            setOf(3, 4), combinedBookVolumeNumbers("3/4 جلد")
        )
        assertTrue(isCombinedLikeBookVolume("3-5/7 جلد"))
        assertEquals("3/4 جلد", normalizeBookVolume("3/4 جلد"))
        assertEquals(
            setOf(3, 4),
            books.volumeNumbers(
                BookEntry(title = "کتاب", volume = "3/4 جلد")
            )
        )
        assertEquals(
            setOf(3, 4),
            titleCombinedBookVolumeNumbers("کتاب 3/4 جلد")
        )
        assertEquals(
            books.bookDedupKey(
                BookEntry(title = "کتاب 3/4 جلد")
            ),
            books.bookDedupKey(
                BookEntry(title = "کتاب", volume = "3/4")
            )
        )
        // Generic جز inside جزیرہ is no volume word.
        assertEquals(
            emptySet<Int>(),
            titleCombinedBookVolumeNumbers("3/4 جزیرہ")
        )
    }

    // F6: DAO TRIM covers the whole Kotlin whitespace
    // set (VT/FF/NBSP/U+2028/U+3000 padding).
    @Test
    fun daoTrimFullWhitespaceSet() = runBlocking {
        val qaDao = db.localQaDao()
        qaDao.insertAll(
            listOf(
                LocalQaEntity(
                    id = "d1", question = "Q", answer = "A",
                    title = "Durood One",
                    category = "\u000BDurood\u3000"
                ),
                LocalQaEntity(
                    id = "d2", question = "Q", answer = "A",
                    title = "Durood Two",
                    category = "\u00A0Durood\u2028"
                ),
                LocalQaEntity(
                    id = "d3", question = "Q", answer = "A",
                    title = "Hidayah Q",
                    bookName = "\u00A0Hidayah\u000B"
                )
            )
        )
        assertEquals(2, qaDao.getByCategory("Durood").size)
        assertEquals(2, qaDao.countByCategory("Durood"))

        val bookDao = db.localBookDao()
        bookDao.insertAll(
            listOf(
                LocalBookEntity(
                    id = "n1", title = "Notes One",
                    type = "\u000Cnotes\u00A0",
                    darja = "\u2028Sadisa\u3000",
                    bookName = "\u00A0Hidayah\u000B"
                )
            )
        )
        assertEquals(1, bookDao.getByType("notes").size)
        assertEquals(
            1, bookDao.getByDarja("Sadisa", null, 10).size
        )
        assertEquals(1, qaDao.getByBookName("Hidayah").size)
    }

    // F7: balanced-paren URLs link whole; wrapped
    // links lose only the wrapper closer.
    @Test
    fun linkifyBalancedParens() {
        val wiki =
            "https://en.wikipedia.org/wiki/X_(disambiguation)"
        assertEquals(wiki, trimLinkifiedUrl(wiki))
        assertEquals(
            wiki, trimLinkifiedUrl("$wiki)")
        )
        assertEquals(
            "https://example.com/a",
            trimLinkifiedUrl("https://example.com/a)")
        )
        assertEquals(
            "https://example.com/a",
            trimLinkifiedUrl("https://example.com/a).")
        )
        val linkified = buildLinkifiedAnnouncementBody(
            "see ($wiki) and https://example.com/b."
        )
        val urls = linkified
            .getLinkAnnotations(0, linkified.length)
            .map {
                (it.item as
                    androidx.compose.ui.text.LinkAnnotation.Url)
                    .url
            }
        assertEquals(
            listOf(wiki, "https://example.com/b"), urls
        )
    }

    // F8: bare/Urdu/Roman ordinals are not name words.
    @Test
    fun ordinalWordsNotNameWords() {
        val books = BookRepository(context, db)
        val exact = BookEntry(
            id = "exact", title = "مسلم ثالث",
            bookName = "مسلم ثالث",
            driveUrl = "https://example.com/a",
            keywords = listOf("مسلم")
        )
        val longer = BookEntry(
            id = "longer", title = "مسلم فقه",
            bookName = "مسلم فقه",
            driveUrl = "https://example.com/b",
            keywords = listOf("مسلم")
        )
        assertEquals(
            listOf("exact", "longer"),
            books.scoreEntries(
                listOf(longer, exact), listOf("مسلم"), null
            ).map { it.first.id }
        )
        val romanExact = BookEntry(
            id = "roman", title = "Hidayah Soum",
            bookName = "Hidayah Soum",
            driveUrl = "https://example.com/c",
            keywords = listOf("hidayah")
        )
        val romanLonger = BookEntry(
            id = "roman2", title = "Hidayah Fiqh",
            bookName = "Hidayah Fiqh",
            driveUrl = "https://example.com/d",
            keywords = listOf("hidayah")
        )
        assertEquals(
            listOf("roman", "roman2"),
            books.scoreEntries(
                listOf(romanLonger, romanExact),
                listOf("hidayah"), null
            ).map { it.first.id }
        )
    }

    // F9: duroode/daroode are generic by root; dard
    // stays a real word.
    @Test
    fun genericDuroodeRoot() {
        assertTrue(QaRepository.isGenericRawToken("duroode"))
        assertTrue(QaRepository.isGenericRawToken("daroode"))
        assertTrue(QaRepository.isGenericRawToken("durood"))
        assertFalse(QaRepository.isGenericRawToken("dard"))

        val repo = QaRepository(context, db)
        val entry = QaEntry(
            id = "g1",
            question = "Durood Pak ki fazilat",
            answer = "A",
            title = "Durood Pak ki fazilat",
            keywordsNorm = listOf("drd", "pk", "fzlt")
        )
        val query = "duroode pak"
        assertEquals(
            listOf("g1"),
            repo.scoreQaEntries(
                listOf(entry), repo.tokenize(query),
                repo.rawQueryTokens(query)
            ).map { it.first.id }
        )
        val dardQuery = "dard fazilat"
        assertTrue(
            repo.scoreQaEntries(
                listOf(entry), repo.tokenize(dardQuery),
                repo.rawQueryTokens(dardQuery)
            ).isEmpty()
        )
    }

    // F10: keywords cap 128 x 128 chars, overlong
    // drops whole; the norm path keeps its 192 cap.
    // Round 38 Area C (NEW-3) supersedes the raw
    // count: shipped durood_016 carries 137 raw
    // keywords, so the raw cap aligns with the norm
    // cap at 192 (the 128-char cap stands).
    @Test
    fun keywordsBounded() {
        val many = (1..200).map { "kw$it" }
        assertEquals(192, normalizeKeywords(many).size)
        val overlong = "x".repeat(129)
        val atCap = "y".repeat(128)
        assertEquals(
            listOf(atCap),
            normalizeKeywords(listOf(overlong, atCap))
        )
        val json = JSONArray(many).toString()
        assertEquals(192, keywordsFromJson(json).size)

        val norm = (1..192).map { "kw$it" }
        assertEquals(192, expandKeywordsNorm(norm).size)
        assertEquals(
            192,
            keywordsFromJson(
                keywordsToJson(norm, 192), 192
            ).size
        )
    }

    // F11a: corrupt-typed Ask history preserves
    // aside, v1 still migrates, read is bounded.
    @Test
    fun askHistoryCorruptPreservedBounded() {
        val prefs = context.getSharedPreferences(
            "ask_history_prefs", Context.MODE_PRIVATE
        )
        prefs.edit()
            .putInt("history_v2", 42)
            .putString("history_v1", "Q\u0001old query")
            .commit()
        val loaded = AskHistoryStore.load(context)
        assertEquals(
            listOf("old query"), loaded.map { it.query }
        )
        assertTrue("history_v2#corrupt_raw" in prefs.all.keys)
        AskHistoryStore.save(
            context, AskMode.QUESTION, "new query"
        )
        assertTrue("history_v2#corrupt_raw" in prefs.all.keys)
        assertEquals(
            "new query",
            AskHistoryStore.load(context).first().query
        )

        // Bounded read: 100 stored lines -> 20 items;
        // a mega line yields the bounded query.
        val raw = (1..100).joinToString("\n") {
            "Q\u0001query $it"
        }
        prefs.edit().putString("history_v2", raw).commit()
        assertEquals(20, AskHistoryStore.load(context).size)
        prefs.edit().putString(
            "history_v2", "Q\u0001" + "x".repeat(100_000)
        ).commit()
        assertEquals(
            AskHistoryStore.MAX_QUERY_CHARS,
            AskHistoryStore.load(context).first().query.length
        )
    }

    // F11b: corrupt milestone set preserves aside;
    // a huge set shrinks to the real completions.
    @Test
    fun milestoneCorruptPreservedBounded() {
        val prefs = context.getSharedPreferences(
            "one_crore_milestone_announcements_prefs",
            Context.MODE_PRIVATE
        )
        prefs.edit()
            .putString("completed_milestones_u1", "junk")
            .commit()
        assertTrue(
            MilestoneAnnouncementManager
                .getCompletedMilestoneIds(context, "u1")
                .isEmpty()
        )
        assertTrue(
            "completed_milestones_u1#corrupt_raw" in
                prefs.all.keys
        )
        MilestoneAnnouncementManager
            .markMilestoneCompletedForUser(
                context, "u1", "milestone_100000"
            )
        assertTrue(
            "milestone_100000" in MilestoneAnnouncementManager
                .getCompletedMilestoneIds(context, "u1")
        )
        assertTrue(
            "completed_milestones_u1#corrupt_raw" in
                prefs.all.keys
        )

        val huge = (1..5_000).map { "junk$it" }.toMutableSet()
        huge.add("milestone_1000000")
        prefs.edit()
            .putStringSet("completed_milestones_u2", huge)
            .commit()
        assertEquals(
            setOf("milestone_1000000"),
            MilestoneAnnouncementManager
                .getCompletedMilestoneIds(context, "u2")
        )
        // Round 42 Area C (F25): the shrunk set writes
        // back under the segmented v2 key and the
        // legacy slot is dropped, not rewritten.
        @Suppress("UNCHECKED_CAST")
        val stored = prefs.all[
            MilestoneAnnouncementManager.completedKey("u2")
        ] as Set<String>
        assertEquals(setOf("milestone_1000000"), stored)
        assertFalse(
            "completed_milestones_u2" in prefs.all.keys
        )
    }

    // F11c: negative retry attempts clamp instead of
    // crashing; corrupt counts preserve aside.
    @Test
    fun retryAttemptClamped() {
        val prefs = context.getSharedPreferences(
            "one_crore_announcement_dispatch_retry",
            Context.MODE_PRIVATE
        )
        val key = AnnouncementScheduledDispatcher
            .encodeRetryKey("ann1", 0L)
        val legacyKey = AnnouncementScheduledDispatcher
            .legacyRetryKey("ann1", 0L)
        prefs.edit()
            .putInt(key, -5)
            .putInt(legacyKey, -3)
            .commit()
        AnnouncementScheduledDispatcher.scheduleRetryAlarm(
            context, "ann1", 0L,
            System.currentTimeMillis()
        )
        assertEquals(1, prefs.all[key])

        val key2 = AnnouncementScheduledDispatcher
            .encodeRetryKey("ann2", 0L)
        prefs.edit().putString(key2, "junk").commit()
        AnnouncementScheduledDispatcher.scheduleRetryAlarm(
            context, "ann2", 0L,
            System.currentTimeMillis()
        )
        assertEquals(1, prefs.all[key2])
        assertTrue("$key2#corrupt_raw" in prefs.all.keys)
    }
}
