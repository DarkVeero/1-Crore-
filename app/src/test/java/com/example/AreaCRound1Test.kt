package com.example

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementAudience
import com.example.announcements.AnnouncementAudienceContext
import com.example.announcements.AnnouncementFrequencyStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementNotificationHelper
import com.example.data.local.AppDatabase
import com.example.data.local.LocalBookEntity
import com.example.data.local.LocalDataMetaEntity
import com.example.data.local.LocalQaEntity
import com.example.data.local.cleanNullText
import com.example.notifications.GroupWeeklyTop3Worker
import com.example.notifications.ReminderScheduler
import com.example.qa.BookRepository
import com.example.qa.LocalDataSync
import com.example.qa.containsWordTrigger
import com.example.qa.isBookRequest
import com.example.qa.isQuestionText
import kotlinx.coroutines.runBlocking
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
import org.robolectric.Shadows
import java.time.ZoneId

// Round 1 Area C (Ask/books/announcements) regression tests.
@RunWith(RobolectricTestRunner::class)
class AreaCRound1Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        AnnouncementFrequencyStore.resetForTest(context)
    }

    @After
    fun tearDown() {
        db.close()
    }

    // (1) JSON null must never become the text "null".
    @Test
    fun jsonNullReadsAsAbsentNotNullText() {
        val obj = JSONObject(
            """{"yearUr":null,"audience":null,"volume":null,"language":null,"title":"Kitab"}"""
        )
        with(LocalDataSync) {
            assertEquals("", obj.strOr("yearUr"))
            assertNull(obj.strOrNull("audience"))
            assertNull(obj.strOrNull("volume"))
            assertEquals("ur", obj.strOr("language", "ur"))
            assertEquals("Kitab", obj.strOr("title"))
        }
        // Rows imported before the fix carry literal "null" — the
        // entity mapping cleans them so fallbacks work again.
        assertEquals("", cleanNullText("null"))
        val entry = LocalBookEntity(
            id = "b1", title = "Kitab", driveUrl = "https://drive.google.com/file/d/x",
            darja = "null", volume = "null", year = "null", yearUr = "null",
            audience = "null", language = "null"
        ).toBookEntry()
        assertEquals("", entry.darja)
        assertNull(entry.volume)
        assertNull(entry.year)
        assertNull(entry.audience)
        assertEquals("ur", entry.language)
        val qa = LocalQaEntity(id = "q1", reference = "null").toQaEntry()
        assertEquals("", qa.reference)
    }

    // (2) More-on-topic is not capped at 300.
    @Test
    fun moreOnTopicReturnsWholeBookPast300() = runBlocking {
        val rows = (1..350).map { i ->
            LocalQaEntity(
                id = "book_$i", question = "Q$i", answer = "A$i",
                bookName = "Big Book", active = true
            )
        }
        db.localQaDao().insertAll(rows)
        assertEquals(350, db.localQaDao().getByBookName("Big Book").size)
    }

    // (5) Audience fails closed: unknown value, null context, stale cache.
    @Test
    fun audienceFailsClosed() {
        assertEquals(AnnouncementAudience.ALL, AnnouncementAudience.fromString(null))
        assertEquals(AnnouncementAudience.ALL, AnnouncementAudience.fromString("all"))
        assertEquals(
            AnnouncementAudience.UNKNOWN,
            AnnouncementAudience.fromString("only_vip_users")
        )
        val targeted = AnnouncementItem(
            id = "a1", title = "T", body = "B",
            targetAudience = AnnouncementAudience.INCOMPLETE_DAILY_TARGET
        )
        assertFalse(AnnouncementFrequencyStore.isAudienceEligible(targeted, null))
        val unknown = targeted.copy(targetAudience = AnnouncementAudience.UNKNOWN)
        assertFalse(
            AnnouncementFrequencyStore.isAudienceEligible(
                unknown, AnnouncementAudienceContext(todayCount = 0, dailyTarget = 2600)
            )
        )
        // Cache: fresh reads back; yesterday's / old cache does not.
        val now = System.currentTimeMillis()
        val ctx = AnnouncementAudienceContext(todayCount = 5, dailyTarget = 2600)
        AnnouncementFrequencyStore.cacheAudienceContext(context, "u1", ctx, nowMillis = now)
        assertNotNull(
            AnnouncementFrequencyStore.readCachedAudienceContext(context, "u1", nowMillis = now)
        )
        assertNull(
            AnnouncementFrequencyStore.readCachedAudienceContext(
                context, "u1", nowMillis = now + 3L * 60 * 60 * 1000
            )
        )
        AnnouncementFrequencyStore.cacheAudienceContext(
            context, "u1", ctx, nowMillis = now - 24L * 60 * 60 * 1000
        )
        assertNull(
            AnnouncementFrequencyStore.readCachedAudienceContext(context, "u1", nowMillis = now)
        )
    }

    // (7) Substring triggers no longer fire inside other words.
    @Test
    fun wordBoundaryTriggers() {
        assertFalse(containsWordTrigger("ghulam rasool", "ula"))
        assertTrue(containsWordTrigger("darja ula", "ula"))
        assertFalse(isBookRequest("notebook chahiye"))
        assertTrue(isBookRequest("notes chahiye"))
        assertTrue(isBookRequest("bahar shariat pdf"))
        assertFalse(isQuestionText("show me the book"))
        assertTrue(isQuestionText("yeh kya hai"))
        val repo = BookRepository(context, db)
        assertNull(repo.parseDarja("Ghulam Rasool ki kitab"))
        assertEquals("عامہ اول", repo.parseDarja("darja ula ki kitab"))
        assertFalse(repo.isSetRequest("Allah ki jild"))
        assertFalse(repo.isSetRequest("small jild"))
        assertTrue(repo.isSetRequest("tamam jilden"))
        assertTrue(repo.isSetRequest("all volumes"))
        // Girls word must not read as boys via the "talba" substring.
        assertEquals("girls", repo.parseAudience("talibat ke papers"))
        assertEquals("boys", repo.parseAudience("talaba ke papers"))
    }

    // (11) Show-once typo edit next day re-shows; edit day passed = expired.
    @Test
    fun showOnceTypoEditNextDayReshows() {
        val now = System.currentTimeMillis()
        val day = 24L * 60 * 60 * 1000
        val editedToday = AnnouncementItem(
            id = "s1", title = "T", body = "B", showOnce = true,
            startAtMillis = now - day, endAtMillis = now + 7 * day,
            updatedAtMillis = now
        )
        assertFalse(AnnouncementFrequencyStore.isShowOnceExpired(editedToday, now))
        assertTrue(
            AnnouncementFrequencyStore.isEligibleToShow(
                context, "u1", editedToday, nowMillis = now, zoneId = ZoneId.of("Asia/Karachi")
            )
        )
        val editedYesterday = editedToday.copy(
            startAtMillis = now - 2 * day, updatedAtMillis = now - day
        )
        assertTrue(AnnouncementFrequencyStore.isShowOnceExpired(editedYesterday, now))
    }

    // (12) Launch extras: no id = no request (spoof guard).
    @Test
    fun launchExtrasRequireId() {
        val spoof = Intent(context, MainActivity::class.java).apply {
            putExtra(AnnouncementNotificationHelper.EXTRA_FROM_ANNOUNCEMENT_NOTIFICATION, true)
            putExtra(AnnouncementNotificationHelper.EXTRA_ANNOUNCEMENT_TITLE, "Fake")
            putExtra(AnnouncementNotificationHelper.EXTRA_ANNOUNCEMENT_BODY, "Tap Join")
            putExtra(AnnouncementNotificationHelper.EXTRA_ANNOUNCEMENT_URL, "https://example.com")
        }
        assertNull(AnnouncementNotificationHelper.extractLaunchRequestFromIntent(spoof))
        val real = Intent(context, MainActivity::class.java).apply {
            putExtra(AnnouncementNotificationHelper.EXTRA_FROM_ANNOUNCEMENT_NOTIFICATION, true)
            putExtra(AnnouncementNotificationHelper.EXTRA_ANNOUNCEMENT_ID, "ann-1")
        }
        assertEquals(
            "ann-1",
            AnnouncementNotificationHelper.extractLaunchRequestFromIntent(real)?.announcementId
        )
    }

    // (8) Readiness needs non-empty tables, not meta alone.
    @Test
    fun readinessRequiresNonEmptyTables() = runBlocking {
        db.localDataMetaDao().upsert(
            LocalDataMetaEntity(LocalDataSync.KEY_STARTER, 12, System.currentTimeMillis(), 0)
        )
        db.localDataMetaDao().upsert(
            LocalDataMetaEntity(LocalDataSync.KEY_BOOKS, 12, System.currentTimeMillis(), 0)
        )
        assertFalse(LocalDataSync.isStarterReady(db))
        assertFalse(LocalDataSync.isBooksReady(db))
        db.localQaDao().insertAll(listOf(LocalQaEntity(id = "q1", question = "Q", answer = "A")))
        // Round 2 Area C: readiness is per-category — notes AND
        // non-notes books must both be present.
        db.localBookDao().insertAll(
            listOf(
                LocalBookEntity(id = "b1", title = "Kitab"),
                LocalBookEntity(id = "n1", title = "Notes", type = "notes")
            )
        )
        assertTrue(LocalDataSync.isStarterReady(db))
        assertTrue(LocalDataSync.isBooksReady(db))
    }

    // (6) A miss is not cached: after data lands the same query hits.
    @Test
    fun offlineMissIsNotCached() = runBlocking {
        val repo = BookRepository(context, db)
        val miss = repo.searchKeyword("bahar shariat", isOnline = false)
        assertTrue(miss.entries.isEmpty())
        db.localDataMetaDao().upsert(
            LocalDataMetaEntity(LocalDataSync.KEY_BOOKS, 12, System.currentTimeMillis(), 1)
        )
        db.localBookDao().insertAll(
            listOf(
                LocalBookEntity(
                    id = "b1", title = "Bahar-e-Shariat",
                    driveUrl = "https://drive.google.com/file/d/abc",
                    keywordsJson = """["bahar","shariat"]""",
                    keywordsText = " bahar shariat "
                )
            )
        )
        val hit = repo.searchKeyword("bahar shariat", isOnline = false)
        assertEquals(listOf("b1"), hit.entries.map { it.id })
    }

    // (10) Notifications off = cannot deliver (not marked dispatched).
    @Test
    fun notificationsDisabledCannotDeliver() {
        AnnouncementNotificationHelper.ensureNotificationChannel(context)
        val shadowNm = Shadows.shadowOf(
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        )
        shadowNm.setNotificationsEnabled(false)
        assertFalse(AnnouncementNotificationHelper.canDeliverNotification(context))
        assertFalse(
            AnnouncementNotificationHelper.showAnnouncementPushNotification(
                context, "Title", "Body", announcementId = "ann-off"
            )
        )
    }

    // (13) Top 3 checks its OWN channel, not the reminder channel.
    @Test
    fun top3ChecksOwnChannel() {
        Shadows.shadowOf(context as android.app.Application)
            .grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        ReminderScheduler.ensureNotificationChannel(context)
        GroupWeeklyTop3Worker.ensureNotificationChannel(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // A channel the user switched off entirely.
        nm.createNotificationChannel(
            NotificationChannel(
                "test_off_channel", "Off", NotificationManager.IMPORTANCE_NONE
            )
        )
        assertFalse(ReminderScheduler.areNotificationsAllowed(context, "test_off_channel"))
        assertTrue(
            ReminderScheduler.areNotificationsAllowed(
                context, GroupWeeklyTop3Worker.CHANNEL_ID
            )
        )
    }
}
