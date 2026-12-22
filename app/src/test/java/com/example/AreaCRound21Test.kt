package com.example

import android.app.NotificationManager
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementAudienceContext
import com.example.announcements.AnnouncementFrequencyStore
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementNotificationHelper
import com.example.announcements.AnnouncementScheduleStore
import com.example.data.local.AppDatabase
import com.example.data.local.LocalBookEntity
import com.example.data.local.keywordsToText
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

// Round 21 Area C regression tests.
@RunWith(RobolectricTestRunner::class)
class AreaCRound21Test {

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
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        AnnouncementFrequencyStore.resetForTest(context)
        AnnouncementScheduleStore.resetForTest(context)
        AnnouncementHistoryStore.resetForTest(context)
        WidgetAndFloatingBridge.setActiveUserId(context, "u_a")
        // POST_NOTIFICATIONS is denied by default at
        // SDK 33+ in Robolectric; without the grant
        // canDeliverNotification() refuses every tray
        // post and the live controls below can never
        // post (Round 1/2 tests grant it the same way).
        Shadows.shadowOf(context as android.app.Application)
            .grantPermissions(
                android.Manifest.permission.POST_NOTIFICATIONS
            )
    }

    @After
    fun tearDown() {
        WidgetAndFloatingBridge.setActiveUserId(context, "u_a")
        db.close()
    }

    private fun trayNotifications() =
        Shadows.shadowOf(
            context.getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager
        ).allNotifications

    private fun dueItem(
        id: String,
        title: String,
        version: Long
    ) = AnnouncementItem(
        id = id, title = title, body = "B",
        startAtMillis = now - day,
        endAtMillis = now + day,
        updatedAtMillis = version
    )

    private suspend fun deliver(item: AnnouncementItem): Boolean =
        AnnouncementNotificationHelper.handleIncomingFcmAnnouncement(
            context = context,
            item = item,
            nowMillis = now,
            userIdOverride = "u_a",
            audienceContextOverride = AnnouncementAudienceContext()
        )

    // P3-1: a stale FCM delivery whose save preserves a
    // NEWER stored copy must not post the stale incoming
    // content (the old gate passed on current == baseline
    // and judged/posted the incoming item). The newer
    // copy is neither consumed nor marked; delivering it
    // itself posts (control).
    @Test
    fun staleFcmDeliveryDoesNotPostOverNewerStoredCopy() = runBlocking<Unit> {
        val v1 = now - 2 * day
        val v2 = now - day
        val newer = dueItem("gate-newer", "New title", v2)
        AnnouncementScheduleStore.saveAnnouncement(context, newer)

        val handledStale = deliver(dueItem("gate-newer", "Old title", v1))
        assertFalse(handledStale)
        assertTrue(trayNotifications().isEmpty())
        assertEquals(
            newer,
            AnnouncementScheduleStore.getAnnouncementById(context, "gate-newer")
        )
        assertFalse(
            AnnouncementScheduleStore.wasPushDispatched(context, "gate-newer", v2)
        )

        // Control: the newer version's own delivery posts
        // and marks its version dispatched.
        assertTrue(deliver(newer))
        assertEquals(1, trayNotifications().size)
        assertTrue(
            AnnouncementScheduleStore.wasPushDispatched(context, "gate-newer", v2)
        )
    }

    // P3-1: same for a preserved PENDING local edit — a
    // stale published delivery must not resurrect the
    // pre-edit / pre-pause form over it. A pending copy
    // identical in content + version (local flags only)
    // is the same announcement and still posts (control).
    @Test
    fun staleFcmDeliveryDoesNotPostOverPendingEdit() = runBlocking<Unit> {
        val v1 = now - day
        val pending = dueItem("gate-pending", "Edited title", 0L).copy(
            active = false,
            cloudPublished = false,
            needsRepush = true,
            pendingOwnerUserId = "u_a"
        )
        AnnouncementScheduleStore.saveAnnouncement(context, pending)

        val handledStale = deliver(dueItem("gate-pending", "Old title", v1))
        assertFalse(handledStale)
        assertTrue(trayNotifications().isEmpty())
        assertEquals(
            pending,
            AnnouncementScheduleStore.getAnnouncementById(context, "gate-pending")
        )
        assertFalse(
            AnnouncementScheduleStore.wasPushDispatched(context, "gate-pending", v1)
        )

        // Control: identical content + version, pending
        // flags/owner only — not a superseding copy.
        val incoming = dueItem("gate-same", "Same title", v1)
        AnnouncementScheduleStore.saveAnnouncement(
            context,
            incoming.copy(
                cloudPublished = false,
                needsRepush = true,
                pendingOwnerUserId = "u_a"
            )
        )
        assertTrue(deliver(incoming))
        assertEquals(1, trayNotifications().size)
        assertTrue(
            AnnouncementScheduleStore.wasPushDispatched(context, "gate-same", v1)
        )
    }

    // P3-1: markPushDispatched never downgrades the
    // guard — a stale-version or version-less mark after
    // a newer dispatch keeps the newer entry (canonical
    // milestone variants included); only the explicit
    // clear resets it.
    @Test
    fun markPushDispatchedNeverDowngrades() {
        val v1 = now - 2 * day
        val v2 = now - day
        val v3 = now
        AnnouncementScheduleStore.markPushDispatched(context, "guard1", v2)
        AnnouncementScheduleStore.markPushDispatched(context, "guard1", v1)
        assertTrue(
            AnnouncementScheduleStore.wasPushDispatched(context, "guard1", v2)
        )
        assertFalse(
            AnnouncementScheduleStore.wasPushDispatched(context, "guard1", v3)
        )
        AnnouncementScheduleStore.markPushDispatched(context, "guard1", 0L)
        assertTrue(
            AnnouncementScheduleStore.wasPushDispatched(context, "guard1", v2)
        )
        assertTrue(
            AnnouncementScheduleStore.wasPushDispatched(context, "guard1", 0L)
        )
        // A newer mark still upgrades.
        AnnouncementScheduleStore.markPushDispatched(context, "guard1", v3)
        assertTrue(
            AnnouncementScheduleStore.wasPushDispatched(context, "guard1", v3)
        )
        // Canonical variants share the one guard.
        AnnouncementScheduleStore.markPushDispatched(
            context, "milestone_+1000000", v2
        )
        AnnouncementScheduleStore.markPushDispatched(
            context, "milestone_1000000", v1
        )
        assertTrue(
            AnnouncementScheduleStore.wasPushDispatched(
                context, "milestone_1000000", v2
            )
        )
        // The explicit clear is still a full reset.
        AnnouncementScheduleStore.clearPushDispatched(context, "guard1")
        assertFalse(
            AnnouncementScheduleStore.wasPushDispatched(context, "guard1", v1)
        )
        AnnouncementScheduleStore.markPushDispatched(context, "guard1", v1)
        assertTrue(
            AnnouncementScheduleStore.wasPushDispatched(context, "guard1", v1)
        )
        assertFalse(
            AnnouncementScheduleStore.wasPushDispatched(context, "guard1", v2)
        )
    }

    // P3-2: a glued Urdu year wrapped in punctuation
    // expands in the fetch text and scores as its parts
    // — words split on non-letter/digit, not whitespace
    // only. Latin-glued codes and longer numbers stay
    // whole, punctuation included.
    @Test
    fun gluedYearPunctuationExpandsInFetchTextAndScorer() {
        for (keyword in listOf(
            "(پیپر2023)", "پیپر2023،", "(2023پیپر)", "2023پیپر،"
        )) {
            val text = keywordsToText(listOf(keyword))
            assertTrue("$keyword -> $text", " پیپر " in text)
            assertTrue("$keyword -> $text", " 2023 " in text)
        }
        val phrase = keywordsToText(listOf("قطبی (پیپر2023)،"))
        assertTrue(" قطبی " in phrase)
        assertTrue(" پیپر " in phrase)
        assertTrue(" 2023 " in phrase)
        // Codes, not years: never split, text unchanged.
        assertEquals(
            " (paper2023) ", keywordsToText(listOf("(paper2023)"))
        )
        assertEquals(" 12023، ", keywordsToText(listOf("12023،")))

        // Entity write carries the parts too.
        val entity = LocalBookEntity.fromBookEntry(
            BookEntry(
                id = "b1", title = "قطبی پیپر2023",
                driveUrl = "https://example.com/p",
                keywords = listOf("پیپر2023،")
            )
        )
        assertTrue(" پیپر " in entity.keywordsText)
        assertTrue(" 2023 " in entity.keywordsText)

        // Book scorer: the punctuated glued keyword scores
        // as its two parts; a punctuated phrase carrying
        // it scores all three words.
        val books = BookRepository(context, db)
        fun entry(id: String, keyword: String) = BookEntry(
            id = id, title = "قطبی پیپر2023", type = "past_paper",
            driveUrl = "https://example.com/p",
            keywords = listOf(keyword)
        )
        for (keyword in listOf("(پیپر2023)", "پیپر2023،")) {
            val byYear = books.scoreEntries(
                listOf(entry("b1", keyword)), listOf("2023"),
                requested = null
            )
            assertEquals(keyword, 1, byYear.size)
            assertEquals(keyword, 1, byYear[0].second)
            val byBoth = books.scoreEntries(
                listOf(entry("b1", keyword)), listOf("پیپر", "2023"),
                requested = null
            )
            assertEquals(keyword, 2, byBoth[0].second)
        }
        val byPhrase = books.scoreEntries(
            listOf(entry("b2", "قطبی (پیپر2023)،")),
            listOf("قطبی", "پیپر", "2023"),
            requested = null
        )
        assertEquals(3, byPhrase[0].second)
        // Latin-glued code in punctuation still never splits.
        assertTrue(
            books.scoreEntries(
                listOf(entry("b3", "(paper2023)")),
                listOf("paper2023"),
                requested = null
            ).isEmpty()
        )
    }
}
