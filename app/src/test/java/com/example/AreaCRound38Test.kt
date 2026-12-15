package com.example

import android.content.Context
import android.content.Intent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementAudienceContext
import com.example.announcements.AnnouncementFrequencyStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementNotificationHelper
import com.example.announcements.AnnouncementScheduleStore
import com.example.announcements.OrderedIdListStore
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.data.local.combinedBookVolumeNumbers
import com.example.data.local.normalizeKeywords
import com.example.data.local.titleCombinedBookVolumeNumbers
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.LocalDataSync
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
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

// Round 38 Area C regression tests (written, not run
// here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound38Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val now = System.currentTimeMillis()
    private val day = 86_400_000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        db = Room.inMemoryDatabaseBuilder(
            context, AppDatabase::class.java
        ).allowMainThreadQueries().build()
        listOf(
            "one_crore_scheduled_announcements_prefs",
            "one_crore_announcements_prefs"
        ).forEach { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE)
                .edit().clear().commit()
        }
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun item(
        id: String,
        version: Long = now,
        pending: Boolean = false
    ) = AnnouncementItem(
        id = id,
        title = "Title $id",
        body = "Body $id",
        startAtMillis = now - 1_000L,
        endAtMillis = now + day,
        updatedAtMillis = version,
        cloudPublished = !pending
    )

    private fun schedulePrefs() = context.getSharedPreferences(
        "one_crore_scheduled_announcements_prefs",
        Context.MODE_PRIVATE
    )

    // NEW-1: a pause/delete retract guard survives the
    // next unrelated save; the guard is count-bounded
    // newest-first with live entries exempt; only the
    // sign-out clear prunes live-only.
    @Test
    fun dispatchedGuardSurvivesUnrelatedSaveBounded() {
        AnnouncementScheduleStore.saveAnnouncement(
            context, item("retracted", version = now)
        )
        AnnouncementScheduleStore.removeAnnouncement(
            context, "retracted", now
        )
        assertTrue(
            AnnouncementScheduleStore.wasPushDispatched(
                context, "retracted", now
            )
        )
        // The unrelated save that used to prune the
        // retracted guard away (live-only prune).
        AnnouncementScheduleStore.saveAnnouncement(
            context, item("unrelated", version = now + 1)
        )
        assertTrue(
            AnnouncementScheduleStore.wasPushDispatched(
                context, "retracted", now
            )
        )

        // Pure prune: 250 entries, one old live entry —
        // live stays, newest non-live fill to 200,
        // the oldest non-live evict.
        val entries = (1..250).map { "id$it:$it" }.toSet() +
            "live_old:1"
        val kept = AnnouncementScheduleStore
            .pruneDispatchedEntries(entries, setOf("live_old"))
        assertEquals(200, kept.size)
        assertTrue("live_old:1" in kept)
        assertTrue("id250:250" in kept)
        assertFalse("id1:1" in kept)

        // Marks alone bound the guard too, newest kept.
        repeat(210) { i ->
            AnnouncementScheduleStore.markPushDispatched(
                context, "mark$i", now + i
            )
        }
        val dispatched = AnnouncementScheduleStore
            .allDispatchedAnnouncementIds(context)
        assertTrue(dispatched.size <= 200)
        assertTrue("mark209" in dispatched)
        assertFalse("mark0" in dispatched)

        // Sign-out clear stays live-only: the removed
        // published copy's guard goes, the preserved
        // pending copy's guard stays.
        AnnouncementScheduleStore.saveAnnouncement(
            context, item("pending_keep", pending = true)
        )
        AnnouncementScheduleStore.markPushDispatched(
            context, "pending_keep", now
        )
        AnnouncementScheduleStore.markPushDispatched(
            context, "gone_after_signout", now
        )
        AnnouncementScheduleStore
            .clearForSignOutOrAccountSwitch(context, "u1")
        assertTrue(
            AnnouncementScheduleStore.wasPushDispatched(
                context, "pending_keep", now
            )
        )
        assertFalse(
            AnnouncementScheduleStore.wasPushDispatched(
                context, "gone_after_signout", now
            )
        )
    }

    // NEW-2: launch-intent ids are bounded/valid-form
    // only, fallback title/body capped, and a
    // definitively-invalid id fetches as Missing —
    // never Unavailable (the billed full-collection
    // fallback) and never throws inside document().
    @Test
    fun launchIntentIdBoundedAndFetchMissing() = runBlocking {
        fun intentWith(id: String) = Intent().apply {
            putExtra(
                AnnouncementNotificationHelper.EXTRA_ANNOUNCEMENT_ID,
                id
            )
            putExtra(
                AnnouncementNotificationHelper.EXTRA_ANNOUNCEMENT_TITLE,
                "t".repeat(500)
            )
            putExtra(
                AnnouncementNotificationHelper.EXTRA_ANNOUNCEMENT_BODY,
                "b".repeat(9_000)
            )
        }
        for (bad in listOf(
            "x".repeat(1_501), "a/b", ".", "..", "__reserved__"
        )) {
            assertNull(
                AnnouncementNotificationHelper
                    .extractLaunchRequestFromIntent(intentWith(bad))
            )
            assertFalse(OrderedIdListStore.isValidAnnouncementId(bad))
        }
        val ok = AnnouncementNotificationHelper
            .extractLaunchRequestFromIntent(intentWith("ann_1"))
        assertEquals("ann_1", ok?.announcementId)
        assertEquals(200, ok?.fallbackTitle?.length)
        assertEquals(4_000, ok?.fallbackBody?.length)
        assertTrue(
            OrderedIdListStore.isValidAnnouncementId("ann_1")
        )

        val repo = DuroodRepository(
            localDb = db,
            firestore = FirebaseFirestore.getInstance(),
            auth = FirebaseAuth.getInstance()
        )
        assertEquals(
            DuroodRepository.AnnouncementByIdResult.Missing,
            repo.fetchAnnouncementByIdDetailed("x".repeat(5_000))
        )
        assertEquals(
            DuroodRepository.AnnouncementByIdResult.Missing,
            repo.fetchAnnouncementByIdDetailed("a/b")
        )
        assertNull(repo.fetchAnnouncementById(".."))
    }

    // NEW-3: the raw keyword cap holds the shipped
    // durood rows (137 raw keywords); a mega keyword
    // drops whole before the copying folds, while a
    // vocalised keyword folding under the char cap
    // survives.
    @Test
    fun keywordCapHoldsShippedDurood() {
        val duroodLike = (1..137).map { "kw$it" }
        assertEquals(137, normalizeKeywords(duroodLike).size)
        assertEquals(
            192,
            normalizeKeywords((1..300).map { "kw$it" }).size
        )
        // Mega raw string: refused on length alone.
        assertEquals(
            listOf("ok"),
            normalizeKeywords(
                listOf("x".repeat(100_000), "ok")
            )
        )
        // Trimmed core past the fold allowance drops.
        assertTrue(
            normalizeKeywords(listOf("y".repeat(600)))
                .isEmpty()
        )
        // Fully vocalised: raw 200 chars folds to 100.
        val vocalised = "د\u064F".repeat(100)
        assertEquals(
            1, normalizeKeywords(listOf(vocalised)).size
        )
    }

    // NEW-4: reversed combined colon/glued forms parse
    // like word-first at field/title/query/dedup; the
    // generic-جز boundary guard stands.
    @Test
    fun reversedCombinedColonGlued() {
        val books = BookRepository(context, db)
        assertEquals(
            setOf(3, 4), combinedBookVolumeNumbers("3/4: jild")
        )
        assertEquals(
            setOf(3, 4), combinedBookVolumeNumbers("3/4jild")
        )
        assertEquals(
            setOf(3, 4), combinedBookVolumeNumbers("(3/4)جلد")
        )
        assertEquals(
            setOf(3, 4),
            titleCombinedBookVolumeNumbers("کتاب 3/4: جلد")
        )
        assertEquals(
            setOf(3, 4),
            titleCombinedBookVolumeNumbers("کتاب 3/4jild")
        )
        assertEquals(
            setOf(3, 4),
            titleCombinedBookVolumeNumbers("کتاب (3/4)جلد")
        )
        assertEquals(3, books.requestedVolume("3/3: jild"))
        assertEquals(3, books.requestedVolume("3/3jild"))
        assertEquals(3, books.requestedVolume("(3/3)جلد"))
        assertNull(books.requestedVolume("3/4jild"))
        assertEquals(
            books.bookDedupKey(BookEntry(title = "کتاب 3/4jild")),
            books.bookDedupKey(
                BookEntry(title = "کتاب", volume = "3/4")
            )
        )
        assertEquals(
            books.bookDedupKey(
                BookEntry(title = "کتاب (3/4)جلد")
            ),
            books.bookDedupKey(
                BookEntry(title = "کتاب جلد 3/4")
            )
        )
        // Generic جز / glued continuations name nothing.
        assertEquals(
            emptySet<Int>(),
            titleCombinedBookVolumeNumbers("3/4 جزیرہ")
        )
        assertEquals(
            emptySet<Int>(),
            titleCombinedBookVolumeNumbers("3/4jildx")
        )
        assertEquals(
            emptySet<Int>(),
            titleCombinedBookVolumeNumbers("3/4 partial")
        )
    }

    // NEW-5: set synonyms form a set only beside a
    // volume/set noun; number-word first-N counts.
    @Test
    fun setSynonymsAndNumberWordFirstN() {
        val books = BookRepository(context, db)
        for (query in listOf(
            "bahar shariat sab jild",
            "bahar shariat sabhi jilden",
            "bahar shariat mukammal set",
            "bahar shariat complete volumes",
            "بہار شریعت سب جلدیں",
            "بہار شریعت کل جلدیں",
            "بہار شریعت مکمل سیٹ"
        )) {
            assertTrue(query, books.isSetRequest(query))
        }
        // Generic contexts: no volume/set noun, or the
        // Urdu word only as a substring — no set.
        for (query in listOf(
            "sab kitab chahiye",
            "mukammal kitab",
            "complete book",
            "سبق جلد",
            "کلاس جلد",
            "mukammal",
            "set chahiye"
        )) {
            assertFalse(query, books.isSetRequest(query))
        }
        assertEquals(
            3, books.firstVolumesCount("pehli teen jild")
        )
        assertEquals(
            3, books.firstVolumesCount("first three volumes")
        )
        assertEquals(
            3, books.firstVolumesCount("پہلی تین جلدیں")
        )
        assertEquals(
            20, books.firstVolumesCount("first twenty volumes")
        )
        assertEquals(
            20, books.firstVolumesCount("pehli bees jild")
        )
        assertNull(
            books.firstVolumesCount("first three chapters")
        )
        assertNull(books.firstVolumesCount("teen jild"))
        // The number word drops from the fetch tokens
        // in the first-N phrase only.
        assertEquals(
            listOf("bahar", "shariat"),
            books.tokenize("bahar shariat pehli teen jild")
        )
    }

    // NEW-6: import fields/ids bounded — core text
    // over bound rejects the row, optional fields
    // drop whole, at-bound rows survive.
    @Test
    fun localImportFieldsBounded() {
        fun qaRow(block: JSONObject.() -> Unit): JSONArray =
            JSONArray().put(JSONObject().apply {
                put("id", "qa1")
                put("question", "Q")
                put("answer", "A")
                put("title", "T")
                block()
            })
        // Mega answer / title / id reject the row.
        assertTrue(
            LocalDataSync.parseQaArray(qaRow {
                put("answer", "a".repeat(32_769))
            }).isEmpty()
        )
        assertTrue(
            LocalDataSync.parseQaArray(qaRow {
                put("title", "t".repeat(2_049))
            }).isEmpty()
        )
        assertTrue(
            LocalDataSync.parseQaArray(qaRow {
                put("id", "i".repeat(257))
            }).isEmpty()
        )
        assertTrue(
            LocalDataSync.parseQaArray(qaRow {
                put("reference", "r".repeat(4_097))
            }).isEmpty()
        )
        // At-bound core text survives whole.
        val atBound = LocalDataSync.parseQaArray(qaRow {
            put("answer", "a".repeat(32_768))
            put("title", "t".repeat(2_048))
        })
        assertEquals(1, atBound.size)
        assertEquals(32_768, atBound[0].answer.length)
        // Optional mega fields drop whole; row stays.
        val optional = LocalDataSync.parseQaArray(qaRow {
            put("bookName", "b".repeat(5_000))
            put("category", "c".repeat(5_000))
            put("linkedDuroodId", "l".repeat(5_000))
            put("linkedDuroodLabel", "l".repeat(5_000))
        })
        assertEquals(1, optional.size)
        assertEquals("", optional[0].bookName)
        assertEquals("", optional[0].category)
        assertEquals("", optional[0].linkedDuroodId)
        assertEquals("", optional[0].linkedDuroodLabel)

        fun bookRow(block: JSONObject.() -> Unit): JSONArray =
            JSONArray().put(JSONObject().apply {
                put("docId", "b1")
                put("title", "Book")
                block()
            })
        assertTrue(
            LocalDataSync.parseBookArray(bookRow {
                put("title", "t".repeat(2_049))
            }).isEmpty()
        )
        assertTrue(
            LocalDataSync.parseBookArray(bookRow {
                put("docId", "i".repeat(257))
            }).isEmpty()
        )
        val book = LocalDataSync.parseBookArray(bookRow {
            put("topic", "t".repeat(5_000))
            put("darja", "d".repeat(5_000))
            put("audience", "a".repeat(5_000))
            put("type", "t".repeat(5_000))
            put("language", "l".repeat(5_000))
        })
        assertEquals(1, book.size)
        assertEquals("", book[0].topic)
        assertEquals("", book[0].darja)
        assertNull(book[0].audience)
        assertEquals("book", book[0].type)
        assertEquals("ur", book[0].language)

        fun duroodRow(block: JSONObject.() -> Unit): JSONArray =
            JSONArray().put(JSONObject().apply {
                put("id", "durood_001")
                put("nameUr", "درود")
                put("fazilatUr", "فضیلت")
                block()
            })
        assertTrue(
            LocalDataSync.parseDuroodArray(duroodRow {
                put("fazilatUr", "f".repeat(32_769))
            }).isEmpty()
        )
        assertTrue(
            LocalDataSync.parseDuroodArray(duroodRow {
                put("hawalaUr", "h".repeat(4_097))
            }).isEmpty()
        )
        assertTrue(
            LocalDataSync.parseDuroodArray(duroodRow {
                put("nameUr", "n".repeat(2_049))
            }).isEmpty()
        )
        assertEquals(
            1, LocalDataSync.parseDuroodArray(duroodRow {}).size
        )
    }

    // NEW-7: corrupt owner stamps preserve aside and
    // block adoption (not absent); a corrupt dispatched
    // set preserves aside before the next mark
    // overwrites it, and a bare string is no entry.
    @Test
    fun corruptOwnerStampsAndDispatchedPreserved() {
        // Unstamped pending work under a corrupt
        // pending-owner stamp: stampStoreOwner must
        // not adopt it for the current account.
        AnnouncementScheduleStore.saveAnnouncement(
            context, item("legacy_pending", pending = true)
        )
        schedulePrefs().edit()
            .putInt("scheduled_pending_owner_user_id", 8)
            .commit()
        AnnouncementScheduleStore.stampStoreOwner(context, "u_b")
        assertEquals(
            AnnouncementScheduleStore.CORRUPT_OWNER_STAMP,
            AnnouncementScheduleStore.pendingOwnerUserId(context)
        )
        val stored = AnnouncementScheduleStore
            .getAnnouncementById(context, "legacy_pending")
        assertEquals("", stored?.pendingOwnerUserId)
        assertTrue(
            "scheduled_pending_owner_user_id#corrupt_raw" in
                schedulePrefs().all.keys
        )
        // The unstamped copy is not dispatchable for
        // the current account while the stamp is corrupt.
        assertFalse(
            AnnouncementScheduleStore.isItemDispatchableForUser(
                stored!!, "u_b",
                AnnouncementScheduleStore.storeOwnerUserId(context),
                AnnouncementScheduleStore.pendingOwnerUserId(context)
            )
        )

        // Corrupt dispatched set: bare string reads
        // empty (never an entry), preserved aside, and
        // the next mark lands without destroying it.
        schedulePrefs().edit()
            .putString("dispatched_push_announcement_ids", "broken")
            .commit()
        assertTrue(
            AnnouncementScheduleStore
                .allDispatchedAnnouncementIds(context).isEmpty()
        )
        assertTrue(
            "dispatched_push_announcement_ids#corrupt_raw" in
                schedulePrefs().all.keys
        )
        AnnouncementScheduleStore.markPushDispatched(
            context, "a1", now
        )
        assertTrue(
            AnnouncementScheduleStore.wasPushDispatched(
                context, "a1", now
            )
        )
        assertTrue(
            "dispatched_push_announcement_ids#corrupt_raw" in
                schedulePrefs().all.keys
        )
    }

    // Minor: the cached audience context clamps on
    // read (negative/mega counts, future stamp).
    @Test
    fun audienceCacheClampedOnRead() {
        AnnouncementFrequencyStore.cacheAudienceContext(
            context, "u1",
            AnnouncementAudienceContext(
                todayCount = -5L,
                dailyTarget = Int.MAX_VALUE,
                lastActiveAtMillis = now + day,
                latestActiveDateKey = "x".repeat(100)
            ),
            nowMillis = now
        )
        val read = AnnouncementFrequencyStore
            .readCachedAudienceContext(context, "u1", now)
        assertEquals(0L, read?.todayCount)
        assertEquals(1_000_000_000, read?.dailyTarget)
        assertEquals(now, read?.lastActiveAtMillis)
        assertNull(read?.latestActiveDateKey)
    }
}
