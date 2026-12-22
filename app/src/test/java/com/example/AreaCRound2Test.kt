package com.example

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementAction
import com.example.announcements.AnnouncementAudience
import com.example.announcements.AnnouncementAudienceContext
import com.example.announcements.AnnouncementFrequencyStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementScheduleStore
import com.example.data.local.AppDatabase
import com.example.data.local.LocalBookEntity
import com.example.data.local.LocalDataMetaEntity
import com.example.data.local.LocalQaEntity
import com.example.notifications.GroupWeeklyTop3Worker
import com.example.notifications.ReminderScheduler
import com.example.qa.LocalDataSync
import com.example.ui.components.buildAnnouncementItemFromForm
import kotlinx.coroutines.runBlocking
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
import java.time.ZonedDateTime

// Round 2 Area C regression tests.
@RunWith(RobolectricTestRunner::class)
class AreaCRound2Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val now = System.currentTimeMillis()
    private val day = 24L * 60 * 60 * 1000

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        AnnouncementFrequencyStore.resetForTest(context)
        AnnouncementScheduleStore.resetForTest(context)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun item(
        id: String = "a1",
        active: Boolean = true,
        start: Long = now - day,
        end: Long = now + day,
        audience: AnnouncementAudience = AnnouncementAudience.ALL,
        showOnce: Boolean = false
    ) = AnnouncementItem(
        id = id, title = "T", body = "B", active = active,
        startAtMillis = start, endAtMillis = end,
        targetAudience = audience, showOnce = showOnce
    )

    private fun refusal(
        ann: AnnouncementItem,
        shown: Boolean = false,
        ctx: AnnouncementAudienceContext? = null
    ) = AnnouncementFrequencyStore.directTapRefusal(
        ann, nowMillis = now, hasShownVersion = shown, audienceContext = ctx
    )

    // P2: only genuine expiry tombstones; paused/future/already-shown do not.
    @Test
    fun directTapRefusalOnlyExpiredTombstones() {
        // A list, not a map: two cases returning the
        // same refusal would collide as map keys and
        // silently drop one assertion. The show-once
        // case starts NOW — a show-once item that
        // started yesterday is EXPIRED by design
        // (Fix 298, start-day rule), not ALREADY_SHOWN.
        val cases = listOf(
            refusal(item()) to AnnouncementFrequencyStore.DirectTapRefusal.NONE,
            refusal(item(active = false)) to
                AnnouncementFrequencyStore.DirectTapRefusal.PAUSED,
            refusal(item(start = now + day, end = now + 2 * day)) to
                AnnouncementFrequencyStore.DirectTapRefusal.FUTURE,
            refusal(item(start = now - 2 * day, end = now - day)) to
                AnnouncementFrequencyStore.DirectTapRefusal.EXPIRED,
            refusal(
                item(showOnce = true, start = now), shown = true
            ) to
                AnnouncementFrequencyStore.DirectTapRefusal.ALREADY_SHOWN
        )
        cases.forEach { (actual, expected) -> assertEquals(expected, actual) }
        assertTrue(
            AnnouncementFrequencyStore.directTapShouldTombstone(
                AnnouncementFrequencyStore.DirectTapRefusal.EXPIRED
            )
        )
        listOf(
            AnnouncementFrequencyStore.DirectTapRefusal.NONE,
            AnnouncementFrequencyStore.DirectTapRefusal.PAUSED,
            AnnouncementFrequencyStore.DirectTapRefusal.FUTURE,
            AnnouncementFrequencyStore.DirectTapRefusal.ALREADY_SHOWN,
            AnnouncementFrequencyStore.DirectTapRefusal.WRONG_AUDIENCE
        ).forEach {
            assertFalse(AnnouncementFrequencyStore.directTapShouldTombstone(it))
        }
        // Paused AND past its window is genuinely expired.
        assertEquals(
            AnnouncementFrequencyStore.DirectTapRefusal.EXPIRED,
            refusal(item(active = false, start = now - 2 * day, end = now - day))
        )
    }

    // P2: audience eligibility is part of the direct-tap refusal.
    @Test
    fun directTapAudienceEligibility() {
        val targeted = item(audience = AnnouncementAudience.INCOMPLETE_DAILY_TARGET)
        // Target complete -> wrong audience; incomplete -> shows.
        assertEquals(
            AnnouncementFrequencyStore.DirectTapRefusal.WRONG_AUDIENCE,
            refusal(targeted, ctx = AnnouncementAudienceContext(todayCount = 2600, dailyTarget = 2600))
        )
        assertEquals(
            AnnouncementFrequencyStore.DirectTapRefusal.NONE,
            refusal(targeted, ctx = AnnouncementAudienceContext(todayCount = 5, dailyTarget = 2600))
        )
        // Unknown audience / unknown user state fail closed; ALL passes.
        assertEquals(
            AnnouncementFrequencyStore.DirectTapRefusal.WRONG_AUDIENCE,
            refusal(item(audience = AnnouncementAudience.UNKNOWN), ctx = AnnouncementAudienceContext())
        )
        assertEquals(
            AnnouncementFrequencyStore.DirectTapRefusal.WRONG_AUDIENCE,
            refusal(targeted, ctx = null)
        )
        assertEquals(AnnouncementFrequencyStore.DirectTapRefusal.NONE, refusal(item(), ctx = null))
    }

    private fun manifestFile(version: Int = 13) = LocalDataSync.ManifestFile(
        url = "https://example.com/starter.json.gz",
        sha256 = "a".repeat(64), bytes = 100, version = version
    )

    // P2: starter with books but no notes must not wipe existing notes.
    @Test
    fun starterEmptyNotesKeepsExistingNotes() = runBlocking {
        db.localBookDao().insertAll(
            listOf(
                LocalBookEntity(id = "n1", title = "Old Notes", type = "notes"),
                LocalBookEntity(id = "b1", title = "Old Book", type = "book")
            )
        )
        val json = """{"qa":[{"id":"q1","question":"Q","answer":"A"}],
            "books":[{"id":"b2","title":"New Book","type":"book"}]}"""
        assertTrue(LocalDataSync.importStarterData(db, json, manifestFile(), allowZeroCounts = true))
        val ids = db.localBookDao().getByType("notes").map { it.id }
        assertEquals(listOf("n1"), ids)
        assertEquals(listOf("b2"), db.localBookDao().getNonNotes().map { it.id })
    }

    // P2: edit preserves action / maxShowsPerWeek / priority.
    @Test
    fun announcementEditPreservesActionCapsPriority() {
        val edited = buildAnnouncementItemFromForm(
            title = "Fixed", body = "Body", isLinkType = false, linkUrl = "",
            buttonText = "Update Now", imageUrl = null,
            targetAudience = AnnouncementAudience.ALL, inactiveDaysThreshold = 3,
            scheduledAtMillis = 0L, isUrgent = false, nowMillis = now,
            existingId = "ann_1", existingStartAtMillis = now - day,
            existingEndAtMillis = now + day, existingScheduledAtMillis = 0L,
            existingMaxShowsPerDay = 5, existingMaxShowsPerWeek = 7,
            existingPriority = 55, existingButtonAction = AnnouncementAction.UPDATE
        )
        assertEquals(AnnouncementAction.UPDATE, edited.buttonAction)
        assertEquals("Update Now", edited.buttonText)
        assertTrue(edited.hasActionButton)
        assertEquals(5, edited.maxShowsPerDay)
        assertEquals(7, edited.maxShowsPerWeek)
        assertEquals(55, edited.priority)

        val shareEdited = buildAnnouncementItemFromForm(
            title = "Fixed", body = "Body", isLinkType = false, linkUrl = "",
            buttonText = "Share", imageUrl = null,
            targetAudience = AnnouncementAudience.ALL, inactiveDaysThreshold = 3,
            scheduledAtMillis = 0L, nowMillis = now,
            existingId = "ann_2", existingStartAtMillis = now - day,
            existingEndAtMillis = now + day,
            existingButtonAction = AnnouncementAction.SHARE
        )
        assertEquals(AnnouncementAction.SHARE, shareEdited.buttonAction)

        // Fresh create keeps form defaults.
        val fresh = buildAnnouncementItemFromForm(
            title = "New", body = "Body", isLinkType = false, linkUrl = "",
            buttonText = "Join", imageUrl = null,
            targetAudience = AnnouncementAudience.ALL, inactiveDaysThreshold = 3,
            scheduledAtMillis = 0L, isUrgent = true, nowMillis = now
        )
        assertEquals(AnnouncementAction.NONE, fresh.buttonAction)
        assertEquals(AnnouncementItem.DEFAULT_MAX_SHOWS_PER_WEEK, fresh.maxShowsPerWeek)
        assertEquals(100, fresh.priority)
    }

    // P3: cross-file id collision guard, both directions.
    @Test
    fun crossFileIdCollisionRejected() = runBlocking {
        assertTrue(LocalDataSync.hasIdCollision(listOf("x", "y"), listOf("y", "z")))
        assertFalse(LocalDataSync.hasIdCollision(listOf("x"), listOf("y")))
        assertFalse(LocalDataSync.hasIdCollision(emptyList(), listOf("y")))

        db.localQaDao().insertAll(
            listOf(
                LocalQaEntity(id = "dup", question = "Durood", category = LocalDataSync.DUROOD_CATEGORY),
                LocalQaEntity(id = "qa1", question = "Q", category = "General")
            )
        )
        // Starter QA claiming the durood id is rejected, data untouched.
        val starterJson = """{"qa":[{"id":"dup","question":"Q","answer":"A"}],
            "notes":[{"id":"n1","title":"Notes","type":"notes"}],
            "books":[{"id":"b1","title":"Book","type":"book"}]}"""
        assertFalse(LocalDataSync.importStarterData(db, starterJson, manifestFile(), allowZeroCounts = true))
        assertEquals(
            LocalDataSync.DUROOD_CATEGORY,
            db.localQaDao().getById("dup")?.category
        )
        // Durood claiming the starter QA id is rejected too.
        val duroodJson = """{"durood":[{"id":"qa1","nameUr":"Name",
            "arabicText":"text"}]}"""
        assertFalse(LocalDataSync.importDuroodData(db, duroodJson, manifestFile(), allowZeroCounts = true))
        assertEquals("General", db.localQaDao().getById("qa1")?.category)
        // A fresh durood id still imports (existing durood swapped).
        val okJson = """{"durood":[{"id":"d2","nameUr":"Name","arabicText":"text"}]}"""
        assertTrue(LocalDataSync.importDuroodData(db, okJson, manifestFile(), allowZeroCounts = true))
        assertNotNull(db.localQaDao().getById("d2"))
        assertNotNull(db.localQaDao().getById("qa1"))
    }

    // P3: remote manifest starter URL must be https; bundled exempt.
    @Test
    fun manifestStarterHttpsRequired() {
        val sha = "a".repeat(64)
        fun manifest(url: String) = """{"version":13,"files":{"starter":
            {"url":"$url","sha256":"$sha","bytes":100,"version":13,
            "entries":{"qa":1,"notes":1,"books":1}}}}"""
        assertNull(
            LocalDataSync.parseManifest(
                manifest("http://example.com/starter.json.gz"),
                requireHttpsUrls = true
            )?.starter
        )
        assertNotNull(
            LocalDataSync.parseManifest(
                manifest("https://example.com/starter.json.gz"),
                requireHttpsUrls = true
            )?.starter
        )
        // Bundled manifest: no URL (APK asset) still parses.
        assertNotNull(LocalDataSync.parseManifest(manifest(""))?.starter)
    }

    // P3: readiness counts per category, not table totals.
    @Test
    fun readinessPerCategoryCounts() = runBlocking {
        db.localDataMetaDao().upsert(
            LocalDataMetaEntity(LocalDataSync.KEY_STARTER, 13, now, 2)
        )
        db.localDataMetaDao().upsert(
            LocalDataMetaEntity(LocalDataSync.KEY_BOOKS, 13, now, 1)
        )
        // Durood rows + notes only: neither starter nor books ready.
        db.localQaDao().insertAll(
            listOf(LocalQaEntity(id = "d1", category = LocalDataSync.DUROOD_CATEGORY))
        )
        db.localBookDao().insertAll(
            listOf(LocalBookEntity(id = "n1", title = "Notes", type = "notes"))
        )
        assertFalse(LocalDataSync.isStarterReady(db))
        assertFalse(LocalDataSync.isBooksReady(db))
        // Real QA + a non-notes book complete every category.
        db.localQaDao().insertAll(listOf(LocalQaEntity(id = "q1", category = "General")))
        db.localBookDao().insertAll(
            listOf(LocalBookEntity(id = "b1", title = "Book", type = "book"))
        )
        assertTrue(LocalDataSync.isStarterReady(db))
        assertTrue(LocalDataSync.isBooksReady(db))
    }

    // P3: Top 3 post-time channel recheck.
    @Test
    fun top3PostTimeChannelRecheck() {
        Shadows.shadowOf(context as android.app.Application)
            .grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(GroupWeeklyTop3Worker.canPostTop3(context))
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // App cannot lower an existing channel's importance; delete
        // and recreate it switched off, as the user would.
        nm.deleteNotificationChannel(GroupWeeklyTop3Worker.CHANNEL_ID)
        nm.createNotificationChannel(
            NotificationChannel(
                GroupWeeklyTop3Worker.CHANNEL_ID, "Top3",
                NotificationManager.IMPORTANCE_NONE
            )
        )
        assertFalse(GroupWeeklyTop3Worker.canPostTop3(context))
    }

    // P3: due marker does not survive the slot being moved later.
    @Test
    fun reminderDueMarkerSlotMovedLater() {
        val zone = ZoneId.of("Asia/Karachi")
        val today = ZonedDateTime.now(zone).toLocalDate()
        fun at(h: Int, plusDays: Long = 0) = today.plusDays(plusDays)
            .atTime(h, 0).atZone(zone)
        val now19 = at(19)
        // Was 18:00 (due, past), moved to 21:00 today: marker dropped.
        assertFalse(
            ReminderScheduler.shouldKeepDueMarker(
                at(18).toInstant().toEpochMilli(),
                at(21).toInstant().toEpochMilli(), 21, 0, now19
            )
        )
        // Slot still 18:00, next trigger tomorrow: marker kept.
        assertTrue(
            ReminderScheduler.shouldKeepDueMarker(
                at(18).toInstant().toEpochMilli(),
                at(18, 1).toInstant().toEpochMilli(), 18, 0, now19
            )
        )
        // Marker time no longer matches the configured slot: dropped.
        assertFalse(
            ReminderScheduler.shouldKeepDueMarker(
                at(17).toInstant().toEpochMilli(),
                at(18, 1).toInstant().toEpochMilli(), 18, 0, now19
            )
        )
    }

    // P3: disabling reminders keeps config + quota.
    @Test
    fun disablingRemindersKeepsQuotaAndConfig() = runBlocking {
        ReminderScheduler.resetForTest(context)
        // Round 9 Area A P2: scheduling is uid-checked — this
        // user is the signed-in/active one.
        com.example.widget.WidgetAndFloatingBridge
            .setActiveUserId(context, "u1")
        ReminderScheduler.scheduleReminders(
            context, enabled = true, r1Hour = 18, r1Minute = 30,
            r2Hour = 21, r2Minute = 15, userId = "u1"
        )
        val todayKey = java.time.LocalDate.now().toString()
        ReminderScheduler.markSlotSentToday(context, todayKey, 1)
        assertFalse(ReminderScheduler.canSendSlotToday(context, todayKey, 1))

        ReminderScheduler.scheduleReminders(
            context, enabled = false, r1Hour = 18, r1Minute = 30,
            r2Hour = 21, r2Minute = 15, userId = "u1"
        )
        val cfg = ReminderScheduler.getSavedScheduleConfig(context)
        assertNotNull(cfg)
        assertFalse(cfg!!.enabled)
        assertEquals(18, cfg.r1Hour)
        assertEquals(30, cfg.r1Minute)
        assertEquals("u1", cfg.userId)
        // Quota survived the disable: slot 1 still spent today.
        assertFalse(ReminderScheduler.canSendSlotToday(context, todayKey, 1))
        assertTrue(ReminderScheduler.canSendSlotToday(context, todayKey, 2))
    }

    // P3: early-fire / clock-back guard.
    @Test
    fun reminderEarlyFireClockBack() {
        val expected = now + 2 * 60 * 60 * 1000L
        assertFalse(ReminderScheduler.isTriggerDue(now, expected))
        // Within the 5-minute tolerance, and at/after the slot: due.
        assertTrue(ReminderScheduler.isTriggerDue(expected - 4 * 60 * 1000L, expected))
        assertTrue(ReminderScheduler.isTriggerDue(expected, expected))
        assertTrue(ReminderScheduler.isTriggerDue(expected + day, expected))
    }

    // P3: pending announcements are exempt from cap eviction.
    @Test
    fun announcementEvictionPendingExempt() {
        val pendingOld = item(id = "pending", start = now - 60 * day)
            .copy(cloudPublished = false)
        val pendingEdit = item(id = "pending-edit", start = now - 59 * day)
            .copy(needsRepush = true)
        val rest = (1..60).map { i ->
            item(id = "a$i", start = now - (60 - i) * day, end = now + day)
        }
        val capped = AnnouncementScheduleStore.capStoredAnnouncements(
            rest + pendingOld + pendingEdit, maxItems = 50
        )
        assertEquals(50, capped.size)
        assertTrue(capped.any { it.id == "pending" })
        assertTrue(capped.any { it.id == "pending-edit" })
        // Newest non-pending fill the remaining slots.
        assertTrue(capped.any { it.id == "a60" })
        assertFalse(capped.any { it.id == "a1" })
        // Under the cap nothing is dropped.
        assertEquals(
            3,
            AnnouncementScheduleStore.capStoredAnnouncements(rest.take(3), 50).size
        )
    }
}
