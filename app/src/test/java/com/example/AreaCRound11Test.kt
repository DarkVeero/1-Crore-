package com.example

import android.app.NotificationManager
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
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.LocalDataSync
import com.example.qa.QaRepository
import com.example.qa.runCatchingCancellable
import com.example.ui.components.isAllowedAskLink
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

// Round 11 Area C regression tests.
// Structural (not directly testable here): the book-miss log
// moving after the spinner clears in AskQuestionDialog (the
// repository time bound it relies on is asserted below), topic
// subscribe force riding the failure retry (Play Services
// subscribe cannot fail on cue in Robolectric), the Scheduled
// refresh re-queue after the 3-attempt bound (ViewModel fetch
// racing owner mutations), and the FCM parsed-launch guard
// (RemoteMessage receipt).
@RunWith(RobolectricTestRunner::class)
class AreaCRound11Test {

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
        WidgetAndFloatingBridge.endAccountDeletion(context, "u_a")
        WidgetAndFloatingBridge.setActiveUserId(context, "u_a")
        db.close()
    }

    private fun futureItem(id: String, version: Long = now - day) =
        AnnouncementItem(
            id = id, title = "T", body = "B",
            startAtMillis = now + day, endAtMillis = now + 2 * day,
            targetAudience = AnnouncementAudience.ALL,
            updatedAtMillis = version
        )

    private fun trayNotifications() =
        Shadows.shadowOf(
            context.getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager
        ).allNotifications

    // P2-1: the unanswered-log write is time-bounded, so an
    // offline Firestore await cannot freeze Book Finder.
    @Test
    fun unansweredLogIsTimeBounded() {
        assertEquals(10_000L, QaRepository.UNANSWERED_LOG_TIMEOUT_MILLIS)
    }

    // P2-2: audience="students"/"general" books belong to both
    // boys and girls searches; a boys-only book still fails a
    // girls filter, and a blank audience uses the keyword
    // fallback instead of hard-rejecting.
    @Test
    fun studentsAndGeneralAudienceMatchBoth() {
        val repo = BookRepository(context, db)
        fun entry(audience: String?, keywords: List<String> = emptyList()) =
            BookEntry(
                id = "b1", title = "Book", type = "book",
                audience = audience, keywords = keywords
            )
        for (both in listOf("students", "general", " Students ")) {
            assertTrue(
                repo.matchesFilters(
                    entry(both), BookRepository.SmartFilters(audience = "boys")
                )
            )
            assertTrue(
                repo.matchesFilters(
                    entry(both), BookRepository.SmartFilters(audience = "girls")
                )
            )
        }
        assertFalse(
            repo.matchesFilters(
                entry("boys"), BookRepository.SmartFilters(audience = "girls")
            )
        )
        assertTrue(
            repo.matchesFilters(
                entry("girls"), BookRepository.SmartFilters(audience = "girls")
            )
        )
        assertTrue(
            repo.matchesFilters(
                entry("  ", listOf("talibaat")),
                BookRepository.SmartFilters(audience = "girls")
            )
        )
        assertFalse(
            repo.matchesFilters(
                entry("  ", listOf("talaba")),
                BookRepository.SmartFilters(audience = "girls")
            )
        )
    }

    // P3-1: the tray notify() gate — deletion and uid mismatch
    // block, a matching account posts.
    @Test
    fun trayGateChecksDeletionAndUid() {
        val gate = AnnouncementNotificationHelper::shouldPostTrayNotification
        assertTrue(gate(false, false, "u_a", "u_a", null))
        assertTrue(gate(false, false, "u_a", null, "u_a"))
        assertTrue(gate(false, false, null, null, null))
        assertFalse(gate(true, false, "u_a", "u_a", "u_a"))
        assertFalse(gate(false, true, "u_a", "u_a", "u_a"))
        // Account switch during the banner download.
        assertFalse(gate(false, false, "u_a", "u_b", null))
        assertFalse(gate(false, false, "u_a", "u_a", "u_b"))
        // Identity vanished entirely.
        assertFalse(gate(false, false, "u_a", null, null))

        // Live: a post for another account never reaches the tray.
        assertFalse(
            AnnouncementNotificationHelper.showAnnouncementPushNotification(
                context = context, title = "T", body = "B",
                announcementId = "n_other", expectedUserId = "u_b"
            )
        )
        assertTrue(trayNotifications().isEmpty())

        // Live: deletion in progress blocks even the owner.
        WidgetAndFloatingBridge.beginAccountDeletion(context, "u_a")
        try {
            assertFalse(
                AnnouncementNotificationHelper.showAnnouncementPushNotification(
                    context = context, title = "T", body = "B",
                    announcementId = "n_del", expectedUserId = "u_a"
                )
            )
            assertTrue(trayNotifications().isEmpty())
        } finally {
            WidgetAndFloatingBridge.endAccountDeletion(context, "u_a")
        }

        // Live: the matching account still posts.
        assertTrue(
            AnnouncementNotificationHelper.showAnnouncementPushNotification(
                context = context, title = "T", body = "B",
                announcementId = "n_ok", expectedUserId = "u_a"
            )
        )
        assertEquals(1, trayNotifications().size)
    }

    // P3-2: scheduleOrDispatch itself re-checks the tombstone —
    // a stale future snapshot neither saves nor arms, and a
    // stored copy the tombstone covers is removed.
    @Test
    fun scheduleOrDispatchRechecksTombstone() {
        AnnouncementScheduleStore.stampStoreOwner(context, "u_a")
        AnnouncementHistoryStore.removeAnnouncementById(context, "u_a", "del1")

        assertFalse(
            AnnouncementScheduledDispatcher.scheduleOrDispatchAnnouncement(
                context, futureItem("del1"), now
            )
        )
        assertNull(AnnouncementScheduleStore.getAnnouncementById(context, "del1"))

        // Stored copy + tombstone: re-delivery removes it.
        AnnouncementScheduleStore.saveAnnouncement(context, futureItem("del2"))
        AnnouncementHistoryStore.removeAnnouncementById(context, "u_a", "del2")
        assertFalse(
            AnnouncementScheduledDispatcher.scheduleOrDispatchAnnouncement(
                context, futureItem("del2"), now
            )
        )
        assertNull(AnnouncementScheduleStore.getAnnouncementById(context, "del2"))

        // A live future item still arms.
        assertTrue(
            AnnouncementScheduledDispatcher.scheduleOrDispatchAnnouncement(
                context, futureItem("live1"), now
            )
        )
        assertTrue(
            AnnouncementScheduleStore.getAnnouncementById(context, "live1") != null
        )
    }

    // P3-5: the cancellable wrap never swallows cancellation,
    // and still soft-fails real errors.
    @Test
    fun runCatchingCancellableRethrowsCancellation() = runBlocking {
        try {
            runCatchingCancellable<Unit> { throw CancellationException() }
            fail("cancellation must propagate")
        } catch (_: CancellationException) {
            // expected
        }
        val soft = runCatchingCancellable<Unit> {
            throw IllegalStateException("boom")
        }
        assertTrue(soft.isFailure)
    }

    // P3-6: book cover URLs follow the strict HTTPS allowlist.
    @Test
    fun coverUrlStrictHttps() {
        assertTrue(isAllowedAskLink("https://www.dawateislami.net/cover.jpg"))
        assertFalse(isAllowedAskLink("http://www.dawateislami.net/cover.jpg"))
        assertFalse(isAllowedAskLink("file:///sdcard/cover.jpg"))
        assertFalse(isAllowedAskLink("content://media/cover"))
        assertFalse(isAllowedAskLink("intent://x#Intent;scheme=https;end"))
        assertFalse(isAllowedAskLink("https://dawateislami.net@evil.example/c.jpg"))
        assertFalse(isAllowedAskLink(""))
    }

    // P3-7: Content-Range start parsing for the resumable
    // download's append validation.
    @Test
    fun contentRangeStartParsing() {
        assertEquals(0L, LocalDataSync.contentRangeStart("bytes 0-99/100"))
        assertEquals(123L, LocalDataSync.contentRangeStart("bytes 123-456/789"))
        assertEquals(123L, LocalDataSync.contentRangeStart("bytes 123-*/*"))
        assertEquals(123L, LocalDataSync.contentRangeStart(" Bytes 123-456/789 "))
        assertNull(LocalDataSync.contentRangeStart(null))
        assertNull(LocalDataSync.contentRangeStart(""))
        assertNull(LocalDataSync.contentRangeStart("bytes */789"))
        assertNull(LocalDataSync.contentRangeStart("bytes 456-123/789"))
        assertNull(LocalDataSync.contentRangeStart("123-456/789"))
        assertNull(LocalDataSync.contentRangeStart("bytes 123-456"))
    }
}
