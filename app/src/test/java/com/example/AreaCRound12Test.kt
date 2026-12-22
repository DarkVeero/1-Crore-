package com.example

import android.app.AlarmManager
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
import com.example.qa.LocalDataSync
import com.example.qa.boundedWebsiteButtonText
import com.example.qa.isCacheFresh
import com.example.ui.components.isValidHttpUrl
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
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

// Round 12 Area C regression tests.
// Structural (not directly testable here): the three Ask dialog
// rerank/AI-find wraps now going through runCatchingCancellable
// (the helper itself is asserted in AreaCRound11Test), the FCM
// retry worker rethrowing CancellationException instead of
// reporting Result.retry / arming the midnight retry from a
// cancelled scope (cancellation cannot be injected into a
// WorkManager worker here), and the banner download's finally
// disconnect (a real socket is not observable in Robolectric).
@RunWith(RobolectricTestRunner::class)
class AreaCRound12Test {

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

    private fun scheduledAlarms() =
        Shadows.shadowOf(
            context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        ).scheduledAlarms

    // P3-3: book source/language are normalized at import like
    // type — padded/mixed-case values land trimmed+lowercase,
    // blank values keep the drive/ur defaults.
    @Test
    fun bookSourceAndLanguageNormalizedAtImport() = runBlocking {
        // A notes row rides along: the Round 3
        // empty-category guard rejects a starter with
        // no notes in the file or on the phone.
        val json = """{"qa":[{"id":"q1","question":"Q","answer":"A"}],
            "notes":[{"id":"n1","title":"Notes","type":"notes"}],
            "books":[
              {"id":"b1","title":"Book One","type":"book",
               "source":" DawatEIslami ","language":" UR "},
              {"id":"b2","title":"Book Two","type":"book",
               "source":"  ","language":" "}
            ]}"""
        val file = LocalDataSync.ManifestFile(
            url = "https://example.com/starter.json.gz",
            sha256 = "a".repeat(64), bytes = 100, version = 13
        )
        assertTrue(LocalDataSync.importStarterData(db, json, file, allowZeroCounts = true))
        val b1 = db.localBookDao().getById("b1")
        assertEquals("dawateislami", b1?.source)
        assertEquals("ur", b1?.language)
        val b2 = db.localBookDao().getById("b2")
        assertEquals("drive", b2?.source)
        assertEquals("ur", b2?.language)
    }

    // P3-5: reschedulePendingAnnouncements must not re-arm a
    // tombstoned stored copy; a live future item still arms.
    @Test
    fun rescheduleDoesNotArmTombstoned() {
        AnnouncementScheduleStore.stampStoreOwner(context, "u_a")
        fun futureItem(id: String) = AnnouncementItem(
            id = id, title = "T", body = "B",
            startAtMillis = now + day, endAtMillis = now + 2 * day,
            targetAudience = AnnouncementAudience.ALL,
            updatedAtMillis = now - day
        )
        AnnouncementScheduleStore.saveAnnouncement(context, futureItem("del1"))
        AnnouncementHistoryStore.removeAnnouncementById(context, "u_a", "del1")

        AnnouncementScheduledDispatcher.reschedulePendingAnnouncements(context, now)
        assertTrue(scheduledAlarms().isEmpty())

        AnnouncementScheduleStore.saveAnnouncement(context, futureItem("live1"))
        AnnouncementScheduledDispatcher.reschedulePendingAnnouncements(context, now)
        assertTrue(scheduledAlarms().isNotEmpty())
    }

    // P3-6: a backwards clock jump (negative cache age) is
    // stale, not fresh; the [0, ttl) window is unchanged.
    @Test
    fun cacheFreshnessRejectsBackwardsClock() {
        val ttl = 60_000L
        assertTrue(isCacheFresh(now, now, ttl))
        assertTrue(isCacheFresh(now - ttl + 1, now, ttl))
        assertFalse(isCacheFresh(now - ttl, now, ttl))
        assertFalse(isCacheFresh(now + 1, now, ttl))
        assertFalse(isCacheFresh(now + day, now, ttl))
    }

    // Round 16 Area C (P3-6) supersedes the old http-accepting
    // policy: announcement URLs are strict https, no userinfo.
    @Test
    fun httpUrlPolicyAcceptsHttpAndHttps() {
        assertTrue(isValidHttpUrl("https://example.com/x"))
        assertFalse(isValidHttpUrl("http://example.com/x"))
        assertFalse(isValidHttpUrl("https://trusted.example@evil.example/x"))
        assertFalse(isValidHttpUrl("ftp://example.com/x"))
        assertFalse(isValidHttpUrl(""))
    }

    // Owner-decision text: the cloud-set website pill text is
    // bounded in display length; blank/absent keeps the
    // built-in default.
    @Test
    fun websiteButtonTextBounded() {
        assertEquals("Coming Soon", boundedWebsiteButtonText(null))
        assertEquals("Coming Soon", boundedWebsiteButtonText("   "))
        assertEquals("Visit akqurbat.com", boundedWebsiteButtonText("  Visit akqurbat.com  "))
        // Round 42 Area A F6: span past 40 reads
        // absent (default), never a mega trim+cut.
        assertEquals(
            "Coming Soon",
            boundedWebsiteButtonText("x".repeat(100))
        )
    }
}
