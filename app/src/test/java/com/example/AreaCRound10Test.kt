package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementAudience
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementNotificationHelper
import com.example.announcements.AnnouncementScheduleStore
import com.example.announcements.AnnouncementScheduledDispatcher
import com.example.data.local.AppDatabase
import com.example.data.local.LocalBookEntity
import com.example.data.local.LocalDataMetaEntity
import com.example.data.local.LocalQaEntity
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.LocalDataSync
import com.example.qa.QaRepository
import com.example.ui.components.isAllowedAskLink
import com.example.ui.components.sourceLineOrNull
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 10 Area C regression tests.
// Structural (not directly testable here): the Scheduled screen no
// longer firing a concurrent refresh, the ViewModel mutation
// generation re-fetch, the subscribe success-listener undo, and
// the dispatcher's per-item tombstone re-read (the armFuture
// tombstone gate it shares is tested below). The firestore.rules
// `type` allowance is DEPLOY PENDING and covered by review, not
// by an emulator run here.
@RunWith(RobolectricTestRunner::class)
class AreaCRound10Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val now = System.currentTimeMillis()
    private val day = 24L * 60L * 60L * 1000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        FirebaseAuth.getInstance().signOut()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        AnnouncementScheduleStore.resetForTest(context)
        AnnouncementHistoryStore.resetForTest(context)
        AnnouncementNotificationHelper.resetForTest(context)
        WidgetAndFloatingBridge.setActiveUserId(context, "u_a")
    }

    @After
    fun tearDown() {
        WidgetAndFloatingBridge.setActiveUserId(context, "u_a")
        db.close()
    }

    private fun futureItem(
        id: String,
        version: Long = now - day,
        title: String = "T"
    ) = AnnouncementItem(
        id = id, title = title, body = "B",
        startAtMillis = now + day, endAtMillis = now + 2 * day,
        targetAudience = AnnouncementAudience.ALL,
        updatedAtMillis = version
    )

    // P2-1: subscribe gate — signed-in only, never signed out or
    // deleting. A signed-out cold start must not resubscribe.
    @Test
    fun topicSubscribeGate() {
        val gate = AnnouncementNotificationHelper::shouldSubscribeToAnnouncementsTopic
        assertTrue(gate("u_a", false, false))
        assertFalse(gate(null, false, false))
        assertFalse(gate("", false, false))
        assertFalse(gate("u_a", true, false))
        assertFalse(gate("u_a", false, true))
        // Live check: Firebase signed out in this test, so the
        // cold-start / onNewToken path is closed even with the
        // signed-out marker cleared.
        assertFalse(
            AnnouncementNotificationHelper.canSubscribeToAnnouncementsTopic(context)
        )
        WidgetAndFloatingBridge.setActiveUserId(context, null)
        assertFalse(
            AnnouncementNotificationHelper.canSubscribeToAnnouncementsTopic(context)
        )
        // ensure/resubscribe while signed out record nothing.
        AnnouncementNotificationHelper.ensureSubscribedToAnnouncementsTopic(context)
        AnnouncementNotificationHelper.resubscribeToAnnouncementsTopic(context)
        assertFalse(AnnouncementNotificationHelper.isTopicSubscribedRecorded(context))
    }

    // P2-2: a pre-delete snapshot landing after the delete must
    // not re-save or re-arm the deleted future announcement.
    @Test
    fun armFutureSkipsTombstonedItem() {
        AnnouncementScheduleStore.stampStoreOwner(context, "u_a")
        AnnouncementHistoryStore.removeAnnouncementById(context, "u_a", "del1")

        val armed = AnnouncementScheduledDispatcher.armFutureCloudAnnouncements(
            context, listOf(futureItem("del1"), futureItem("live1")), now
        )
        assertEquals(1, armed)
        assertNull(AnnouncementScheduleStore.getAnnouncementById(context, "del1"))
        assertTrue(
            AnnouncementScheduleStore.getAnnouncementById(context, "live1") != null
        )
    }

    // P2-2 edit twin: a pre-edit snapshot must not overwrite the
    // newer stored copy.
    @Test
    fun armFutureSkipsStaleEditSnapshot() {
        AnnouncementScheduleStore.stampStoreOwner(context, "u_a")
        val edited = futureItem("e1", version = now, title = "Edited")
        AnnouncementScheduleStore.saveAnnouncement(context, edited)

        val armed = AnnouncementScheduledDispatcher.armFutureCloudAnnouncements(
            context, listOf(futureItem("e1", version = now - day, title = "Old")), now
        )
        assertEquals(0, armed)
        assertEquals(
            "Edited",
            AnnouncementScheduleStore.getAnnouncementById(context, "e1")?.title
        )
    }

    // P3-3: empty-token search reports data-not-ready while the
    // data downloads (dialog shows the downloading line and does
    // not log unanswered), and a plain miss once ready.
    @Test
    fun emptyTokenSearchReportsReadiness() = runBlocking {
        val qa = QaRepository(context, db)
        val books = BookRepository(context, db)

        val qaMiss = qa.searchKeyword("???")
        assertTrue(qaMiss.entries.isEmpty())
        assertTrue(qaMiss.dataNotReady)
        assertTrue(qaMiss.downloading)

        val bookMiss = books.searchKeyword("???")
        assertTrue(bookMiss.entries.isEmpty())
        assertTrue(bookMiss.dataNotReady)

        // Data lands: the same query is a plain miss again.
        db.localQaDao().insertAll(
            listOf(LocalQaEntity(id = "q1", question = "Q", category = "General"))
        )
        db.localBookDao().insertAll(
            listOf(
                LocalBookEntity(id = "n1", title = "Notes", type = "notes"),
                LocalBookEntity(id = "b1", title = "Book", type = "book")
            )
        )
        db.localDataMetaDao().upsert(
            LocalDataMetaEntity(LocalDataSync.KEY_STARTER, 12, now, 3)
        )
        db.localDataMetaDao().upsert(
            LocalDataMetaEntity(LocalDataSync.KEY_BOOKS, 12, now, 1)
        )
        val qaReady = qa.searchKeyword("???")
        assertFalse(qaReady.dataNotReady)
        assertFalse(qaReady.downloading)
        assertFalse(books.searchKeyword("???").dataNotReady)
    }

    // P3-4: girls fallback accepts "talibaat" like the parser.
    @Test
    fun girlsFallbackAcceptsTalibaat() {
        val repo = BookRepository(context, db)
        assertEquals("girls", repo.parseAudience("talibaat ke papers"))
        val entry = BookEntry(
            id = "g1", title = "Papers", type = "past_paper",
            audience = null, keywords = listOf("talibaat", "papers")
        )
        assertTrue(
            repo.matchesFilters(
                entry, BookRepository.SmartFilters(audience = "girls")
            )
        )
        val boysEntry = entry.copy(keywords = listOf("talaba", "papers"))
        assertFalse(
            repo.matchesFilters(
                boysEntry, BookRepository.SmartFilters(audience = "girls")
            )
        )
    }

    // P3-5: blank hawala prints no Source line anywhere.
    @Test
    fun blankHawalaOmitsSourceLine() {
        assertNull(sourceLineOrNull(""))
        assertNull(sourceLineOrNull("   "))
        assertEquals(
            "Source: Bahar-e-Shariat",
            sourceLineOrNull("Bahar-e-Shariat")
        )
        assertEquals(
            "Source: Bahar-e-Shariat",
            sourceLineOrNull("  Bahar-e-Shariat  ")
        )
    }

    // P3-6: the v1-asset fallback stamps v1 (no newer version,
    // no newer SHA), so the real update still downloads.
    @Test
    fun bundledFallbackStampsActualVersion() = runBlocking {
        val newer = LocalDataSync.ManifestFile(
            url = "https://example.com/starter.json.gz",
            sha256 = "a".repeat(64), bytes = 100, version = 14,
            qaCount = 99, notesCount = 99, booksCount = 99
        )
        val fallback = LocalDataSync.bundledFallbackFile(newer)
        assertEquals(1, fallback.version)
        assertEquals("", fallback.sha256)
        assertEquals(0, fallback.qaCount)

        // v1 content imports under the fallback descriptor (the
        // newer counts would have rejected it) and meta says v1.
        val json = """{"qa":[{"id":"q1","question":"Q","answer":"A"}],
            "notes":[{"id":"n1","title":"Notes","type":"notes"}],
            "books":[{"id":"b1","title":"Book","type":"book"}]}"""
        assertTrue(LocalDataSync.importStarterData(db, json, fallback, allowZeroCounts = true))
        assertEquals(
            1,
            db.localDataMetaDao().getMeta(LocalDataSync.KEY_STARTER)?.version
        )
        assertEquals(
            1,
            db.localDataMetaDao().getMeta(LocalDataSync.KEY_BOOKS)?.version
        )
    }

    // Owner-decision mismatch: unanswered log ids are unique per
    // log and the type is bounded to the rules' two values.
    @Test
    fun unansweredLogIdUniqueAndTypeBounded() {
        val a = QaRepository.unansweredLogId(now)
        val b = QaRepository.unansweredLogId(now)
        assertNotEquals(a, b)
        assertTrue(a.matches(Regex("^[a-zA-Z0-9_\\-]+$")))
        assertTrue(a.length <= 128)
        assertEquals("book", QaRepository.normalizedUnansweredType("book"))
        assertEquals(
            "question", QaRepository.normalizedUnansweredType("question")
        )
        assertEquals(
            "question", QaRepository.normalizedUnansweredType("anything-else")
        )
    }

    // Owner-decision mismatch: the AK website pill URL follows
    // the same strict HTTPS rule as Ask links.
    @Test
    fun websitePillUrlStrictHttps() {
        assertTrue(isAllowedAskLink("https://akqurbat.com"))
        assertTrue(isAllowedAskLink("https://www.akqurbat.com/shop"))
        assertFalse(isAllowedAskLink("http://akqurbat.com"))
        assertFalse(isAllowedAskLink("javascript:alert(1)"))
        assertFalse(isAllowedAskLink("intent://x#Intent;scheme=https;end"))
        assertFalse(isAllowedAskLink("https://akqurbat.com@evil.example"))
        assertFalse(isAllowedAskLink(""))
    }
}
