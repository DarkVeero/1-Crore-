package com.example

import android.content.Context
import android.content.Intent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementAction
import com.example.announcements.AnnouncementAudience
import com.example.announcements.AnnouncementAudienceContext
import com.example.announcements.AnnouncementFrequencyStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementNotificationHelper
import com.example.announcements.AnnouncementScheduleStore
import com.example.announcements.AnnouncementScheduledDispatcher
import com.example.data.local.AppDatabase
import com.example.data.local.DailyCountEntity
import com.example.qa.BookRepository
import com.example.qa.QaEntry
import com.example.qa.QaRepository
import com.example.qa.QaTopicRow
import com.example.qa.remainingTimeoutMillis
import com.example.ui.components.previewText
import com.example.ui.screens.scheduledAnnouncementPreview
import com.example.ui.shouldRecordAnnouncementShown
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 15 Area C regression tests.
// Structural (not directly testable here): the transient-fetch
// popup protection and the schedule-store sync inside
// MainViewModel (private, flow-driven) — the shared
// stillActiveShownCandidate rule they now route through is
// asserted below with the exact candidate shape the transient
// branch builds (fallback + shown copy), and the all-fields
// compare the sync uses is asserted directly. The deadline
// re-arming at the three 15s call sites is likewise structural;
// its pure timeout rule is asserted below.
@RunWith(RobolectricTestRunner::class)
class AreaCRound15Test {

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
        AnnouncementFrequencyStore.resetForTest(context)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun item(
        id: String = "a1",
        start: Long = now - day,
        end: Long = now + day
    ) = AnnouncementItem(
        id = id, title = "T", body = "B",
        startAtMillis = start, endAtMillis = end,
        updatedAtMillis = now - day
    )

    // P2-1: reversed "2 jild" reads the numeric group, in both
    // volume parsers; the forward form and bounds still hold.
    @Test
    fun reversedVolumeParses() {
        val repo = BookRepository(context, db)
        assertEquals(2, repo.requestedVolume("bahar e shariat 2 jild"))
        assertEquals(2, repo.requestedVolume("bahar e shariat jild 2"))
        assertEquals(3, repo.requestedVolume("3 volume hidayah"))
        assertEquals(3, repo.requestedVolume("hidayah volume 3"))
        assertNull(repo.requestedVolume("hidayah 0 jild"))
        assertNull(repo.requestedVolume("hidayah 9999999999 jild"))
        assertNull(repo.requestedVolume("hidayah"))
        assertEquals(3, repo.firstVolumesCount("pehli 3 jild"))
        assertEquals(3, repo.firstVolumesCount("3 jild pehli"))
        assertNull(repo.firstVolumesCount("9999999999 jild pehli"))
    }

    // P2-2: the transient branch's candidate shape (empty
    // fallback + the shown copy) keeps a still-active open
    // popup; a paused/expired/acted copy does not stay, and a
    // newer urgent fallback preempts.
    @Test
    fun transientFallbackKeepsStillActivePopup() {
        val shown = item()
        fun stillActive(
            candidate: AnnouncementItem,
            urgent: Boolean = false,
            acted: Boolean = false
        ) = AnnouncementFrequencyStore.stillActiveShownCandidate(
            shown = candidate,
            candidates = listOf(candidate),
            nowMillis = now,
            audienceContext = AnnouncementAudienceContext(),
            hasNewerUrgentCandidate = urgent,
            hasActedOnVersion = { acted }
        )

        assertEquals(shown, stillActive(shown))
        assertNull(stillActive(shown.copy(active = false)))
        assertNull(stillActive(item(end = now - 1L)))
        assertNull(stillActive(shown, acted = true))
        assertNull(stillActive(shown, urgent = true))
        assertNull(
            AnnouncementFrequencyStore.stillActiveShownCandidate(
                shown = null,
                candidates = emptyList(),
                nowMillis = now,
                audienceContext = AnnouncementAudienceContext(),
                hasNewerUrgentCandidate = false,
                hasActedOnVersion = { false }
            )
        )
    }

    // P2-3: an optimistic (unconfirmed) direct show records
    // nothing and does not consume the guard; confirmation (or
    // a non-direct show) records exactly once.
    @Test
    fun optimisticDirectShowDoesNotConsumeGuard() {
        assertFalse(
            shouldRecordAnnouncementShown(
                isDirect = true, isLiveConfirmed = false,
                alreadyRecorded = false
            )
        )
        assertTrue(
            shouldRecordAnnouncementShown(
                isDirect = true, isLiveConfirmed = true,
                alreadyRecorded = false
            )
        )
        assertFalse(
            shouldRecordAnnouncementShown(
                isDirect = true, isLiveConfirmed = true,
                alreadyRecorded = true
            )
        )
        assertTrue(
            shouldRecordAnnouncementShown(
                isDirect = false, isLiveConfirmed = false,
                alreadyRecorded = false
            )
        )
        assertFalse(
            shouldRecordAnnouncementShown(
                isDirect = false, isLiveConfirmed = false,
                alreadyRecorded = true
            )
        )
    }

    // P3-1: neither preview splits a surrogate pair.
    @Test
    fun previewsSurrogateSafe() {
        val emoji = "\uD83D\uDE00"
        // Ask preview: no word boundary in the search window,
        // the cut lands on the floor through the emoji pair.
        val answer = "a".repeat(309) + emoji + "a".repeat(100)
        val preview = previewText(answer)
        assertEquals(309, preview.length)
        assertFalse(preview.last().isHighSurrogate())
        // Short answers pass through whole.
        assertEquals("short $emoji", previewText("short $emoji"))

        // Messages-history delete-confirm preview (shared helper).
        val historyPreview = scheduledAnnouncementPreview(
            AnnouncementItem(
                id = "m1", title = "",
                body = "a".repeat(79) + emoji + "tail"
            )
        )
        assertEquals(79, historyPreview.length)
        assertFalse(historyPreview.last().isHighSurrogate())
    }

    // P3-2: a stored single digit is a scorer word (question,
    // book name, topic row); a single letter still drops.
    @Test
    fun singleDigitStoredWordsScore() {
        val repo = QaRepository(context, db)
        assertEquals(
            setOf("5", "nhr"),
            repo.storedScorerWords("5 Nehry a")
        )

        // Keyword credit alone (1) is below the floor; the
        // stored "5" + "nehry" question hits carry it over.
        val scored = repo.scoreQaEntries(
            listOf(
                QaEntry(
                    id = "q1", question = "5 nehry kahan hain",
                    answer = "A", keywordsNorm = listOf("nhr")
                ),
                QaEntry(
                    id = "q2", question = "7 nehry kahan hain",
                    answer = "A", keywordsNorm = listOf("nhr")
                )
            ),
            repo.tokenize("5 nehry")
        )
        assertEquals(listOf("q1"), scored.map { it.first.id })

        // Topic rows hit on the digit alone.
        val row = QaTopicRow(
            id = "q1", title = "", question = "5 nehry",
            questionUr = ""
        )
        assertEquals(1, repo.topicRowHits(row, listOf("5")))
        assertEquals(0, repo.topicRowHits(row, listOf("7")))
    }

    // P3-3: announcement extras honoured once, on fresh
    // delivery only, and consumed either way.
    @Test
    fun announcementIntentConsumedOnce() {
        fun tapIntent() = Intent().apply {
            putExtra(
                AnnouncementNotificationHelper
                    .EXTRA_FROM_ANNOUNCEMENT_NOTIFICATION, true
            )
            putExtra(
                AnnouncementNotificationHelper.EXTRA_ANNOUNCEMENT_ID,
                "a1"
            )
            putExtra(
                AnnouncementNotificationHelper.EXTRA_ANNOUNCEMENT_TITLE,
                "T"
            )
            putExtra("announcement_id", "a1")
        }

        val fresh = tapIntent()
        assertEquals(
            "a1",
            consumeAnnouncementLaunchRequest(fresh, isFreshCreate = true)
                ?.announcementId
        )
        assertFalse(
            fresh.hasExtra(
                AnnouncementNotificationHelper.EXTRA_ANNOUNCEMENT_ID
            )
        )
        assertFalse(fresh.hasExtra("announcement_id"))
        // Recreation replay: nothing left to extract.
        assertNull(
            consumeAnnouncementLaunchRequest(fresh, isFreshCreate = true)
        )

        // A recreation carrying the original intent is refused
        // AND consumed.
        val recreated = tapIntent()
        assertNull(
            consumeAnnouncementLaunchRequest(
                recreated, isFreshCreate = false
            )
        )
        assertFalse(
            recreated.hasExtra(
                AnnouncementNotificationHelper.EXTRA_ANNOUNCEMENT_ID
            )
        )

        // An unrelated launch keeps its extras. (The
        // bare "id"/"title" keys are announcement
        // aliases since Round 16 — a raw FCM tap
        // carries them — so an unrelated launch is
        // judged on keys no announcement path reads.)
        val unrelated = Intent().apply {
            putExtra("deep_link_id", "keep")
            putExtra("deep_link_title", "keep")
        }
        assertNull(
            consumeAnnouncementLaunchRequest(unrelated, isFreshCreate = true)
        )
        assertEquals("keep", unrelated.getStringExtra("deep_link_id"))
        assertEquals(
            "keep", unrelated.getStringExtra("deep_link_title")
        )
    }

    // P3-4: the schedule-store sync compare covers every cloud
    // field; local-only pending flags alone are not a change.
    @Test
    fun scheduleSyncCompareAllFields() {
        val base = item()
        fun changed(other: AnnouncementItem) =
            !AnnouncementScheduleStore.sameAnnouncementContent(base, other) ||
                base.updatedAtMillis != other.updatedAtMillis

        assertFalse(changed(base))
        assertFalse(
            changed(
                base.copy(
                    cloudPublished = false, needsRepush = true,
                    pendingOwnerUserId = "u_a"
                )
            )
        )
        assertTrue(changed(base.copy(imageUrl = "https://example.com/i.png")))
        assertTrue(changed(base.copy(buttonText = "Join")))
        assertTrue(
            changed(base.copy(buttonAction = AnnouncementAction.LINK))
        )
        assertTrue(changed(base.copy(buttonUrl = "https://example.com")))
        assertTrue(changed(base.copy(maxShowsPerDay = 1)))
        assertTrue(changed(base.copy(maxShowsPerWeek = 2)))
        assertTrue(changed(base.copy(priority = 5)))
        assertTrue(changed(base.copy(scheduledAtMillis = now + day)))
        assertTrue(
            changed(
                base.copy(
                    targetAudience = AnnouncementAudience.INACTIVE_DAYS
                )
            )
        )
        assertTrue(changed(base.copy(inactiveDaysThreshold = 7)))
        assertTrue(changed(base.copy(isUrgent = true)))
        assertTrue(changed(base.copy(showOnce = true)))
        assertTrue(changed(base.copy(authorEmail = "owner@example.com")))
        assertTrue(changed(base.copy(updatedAtMillis = now)))
    }

    // P3-5: timeouts align to the remaining total, never 0
    // (HttpURLConnection reads 0 as infinite).
    @Test
    fun remainingTimeoutAlignsToDeadline() {
        val deadline = 100_000L
        // Fresh phase: the cap wins.
        assertEquals(
            5_000, remainingTimeoutMillis(deadline, deadline - 15_000L, 5_000)
        )
        assertEquals(
            8_000, remainingTimeoutMillis(deadline, deadline - 15_000L, 8_000)
        )
        // Near the deadline: only what is left.
        assertEquals(
            2_000, remainingTimeoutMillis(deadline, deadline - 2_000L, 8_000)
        )
        assertEquals(
            1, remainingTimeoutMillis(deadline, deadline - 1L, 8_000)
        )
        // At/past the deadline: the 1ms floor, never infinite.
        assertEquals(1, remainingTimeoutMillis(deadline, deadline, 8_000))
        assertEquals(
            1, remainingTimeoutMillis(deadline, deadline + 5_000L, 8_000)
        )
    }

    // P3-6: a future-dated count is not activity — the
    // dispatcher resolver (and its DAO queries) stay past-only,
    // so the inactive audience still matches.
    @Test
    fun futureCountDoesNotRefreshInactivity() = runBlocking {
        // Identity seam: Firebase is initialised and
        // signed out in this sandbox, so resolveUserId
        // returns FALLBACK_USER_ID despite the override
        // (verifiedUserId refuses a non-matching
        // override). Seed and resolve under the
        // fallback id so the audience is judged on the
        // future-count rule, not the sandbox identity.
        val userId =
            com.example.widget.WidgetAndFloatingBridge
                .FALLBACK_USER_ID
        val zone = ZoneId.of("UTC")
        val today = LocalDate.of(2026, 11, 16)
        val todayNoon = today.atTime(12, 0).atZone(zone)
            .toInstant().toEpochMilli()
        val sixDaysAgo = today.minusDays(6)
        val futureDay = today.plusDays(3)

        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId, dateKey = sixDaysAgo.toString(),
                count = 100L,
                updatedAtMillis = sixDaysAgo.atTime(12, 0).atZone(zone)
                    .toInstant().toEpochMilli()
            )
        )
        // Future count, stamped in the future.
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId, dateKey = futureDay.toString(),
                count = 100L,
                updatedAtMillis = futureDay.atTime(12, 0).atZone(zone)
                    .toInstant().toEpochMilli()
            )
        )

        val (_, audience) = AnnouncementScheduledDispatcher
            .resolveAudienceContextFromDatabase(
                context = context, db = db, userIdOverride = userId,
                nowMillis = todayNoon, zoneId = zone
            )
        assertTrue(audience.lastActiveAtMillis in 1L..todayNoon)
        assertTrue(
            audience.lastActiveAtMillis <= todayNoon - 3L * day
        )
        assertEquals(sixDaysAgo.toString(), audience.latestActiveDateKey)

        val announcement = AnnouncementItem(
            id = "ann_inactive_future", title = "T", body = "B",
            startAtMillis = todayNoon - 3_600_000L,
            endAtMillis = todayNoon + day,
            targetAudience = AnnouncementAudience.INACTIVE_DAYS,
            inactiveDaysThreshold = 3
        )
        assertTrue(
            AnnouncementFrequencyStore.isAudienceEligible(
                announcement, audience,
                nowMillis = todayNoon, zoneId = zone
            )
        )
    }
}
