package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementFrequencyStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.RisalaAnnouncementPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDateTime
import java.time.ZoneId

// Owner rule (16 Dec 2026): weekly risala notification once a
// day, launch day (Jumma) + Hafta/Itwaar/Somwaar only, Mangal
// se band — offline/restart par bhi repeat nahi. Every other
// announcement show-once per version.
@RunWith(RobolectricTestRunner::class)
class RisalaAnnouncementPolicyTest {

    private lateinit var context: Context
    private val pkt: ZoneId = ZoneId.of("Asia/Karachi")

    // Jumma 11 Dec 2026, 10:08 PKT — a real risala launch slot.
    private fun pktMillis(day: Int, hour: Int = 10, minute: Int = 8): Long =
        LocalDateTime.of(2026, 12, day, hour, minute)
            .atZone(pkt).toInstant().toEpochMilli()

    private fun risalaMain(startDay: Int = 11) = AnnouncementItem(
        id = "weekly_risala_iman-ki-hifazat-ke-17-tariqe",
        title = "Weekly Booklet Announced",
        body = "Is hafte ka risala aa gaya: Iman Ki Hifazat Ke 17 Tariqe — 7.3 MB, 17 pages.",
        startAtMillis = pktMillis(startDay),
        scheduledAtMillis = pktMillis(startDay),
        endAtMillis = pktMillis(startDay) + 7L * 24 * 60 * 60 * 1000,
        updatedAtMillis = pktMillis(startDay)
    )

    private fun risalaReminder(startDay: Int = 11) = risalaMain(startDay).copy(
        id = "weekly_risala_iman-ki-hifazat-ke-17-tariqe_reminder",
        startAtMillis = pktMillis(startDay) + 24L * 60 * 60 * 1000,
        scheduledAtMillis = pktMillis(startDay) + 24L * 60 * 60 * 1000
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AnnouncementFrequencyStore.resetForTest(context)
    }

    @Test
    fun risalaDetectionByIdAndTitle() {
        assertTrue(RisalaAnnouncementPolicy.isRisalaAnnouncement(risalaMain()))
        assertTrue(RisalaAnnouncementPolicy.isRisalaAnnouncement(risalaReminder()))
        assertTrue(
            RisalaAnnouncementPolicy.isRisalaAnnouncement(
                AnnouncementItem(id = "manual1", title = "Weekly Booklet Announced", body = "x")
            )
        )
        assertFalse(
            RisalaAnnouncementPolicy.isRisalaAnnouncement(
                AnnouncementItem(id = "ann1", title = "New update", body = "x")
            )
        )
        assertEquals(
            "weekly_risala_iman-ki-hifazat-ke-17-tariqe",
            RisalaAnnouncementPolicy.familyId(risalaReminder().id)
        )
    }

    @Test
    fun windowIsLaunchPlusThreeDaysThenBand() {
        val main = risalaMain()
        // Jumma 11 launch, Hafta 12, Itwaar 13, Somwaar 14: eligible.
        for (day in 11..14) {
            assertTrue(
                "day $day",
                RisalaAnnouncementPolicy.isEligibleDay(main, pktMillis(day, 18), emptyList())
            )
        }
        // Mangal 15 onwards: band, even though the doc window is 7 days.
        for (day in 15..18) {
            assertFalse(
                "day $day",
                RisalaAnnouncementPolicy.isEligibleDay(main, pktMillis(day, 18), emptyList())
            )
            assertTrue(RisalaAnnouncementPolicy.isWindowExpired(main, pktMillis(day, 18)))
        }
        // Reminder doc (starts Hafta) shares the same launch window.
        assertTrue(
            RisalaAnnouncementPolicy.isEligibleDay(risalaReminder(), pktMillis(14, 18), emptyList())
        )
        assertFalse(
            RisalaAnnouncementPolicy.isEligibleDay(risalaReminder(), pktMillis(15, 18), emptyList())
        )
    }

    @Test
    fun oncePerDayAcrossFamily() {
        val main = risalaMain()
        val shownSaturdayMorning = listOf(pktMillis(12, 9))
        // Same PKT day again (evening, offline reopen): no repeat.
        assertFalse(
            RisalaAnnouncementPolicy.isEligibleDay(main, pktMillis(12, 21), shownSaturdayMorning)
        )
        assertFalse(
            RisalaAnnouncementPolicy.isEligibleDay(
                risalaReminder(), pktMillis(12, 21), shownSaturdayMorning
            )
        )
        // Next day: one more show allowed.
        assertTrue(
            RisalaAnnouncementPolicy.isEligibleDay(main, pktMillis(13, 9), shownSaturdayMorning)
        )
    }

    @Test
    fun unknownLaunchAnchorsOnFirstShow() {
        val manual = AnnouncementItem(
            id = "weekly_risala_manual", title = "Weekly Booklet Announced", body = "x"
        )
        // Never shown: today is day zero of the window.
        assertTrue(
            RisalaAnnouncementPolicy.isEligibleDay(manual, pktMillis(11), emptyList())
        )
        // First shown Jumma 11: Somwaar 14 last day, Mangal band.
        val firstShow = listOf(pktMillis(11, 12))
        assertTrue(RisalaAnnouncementPolicy.isEligibleDay(manual, pktMillis(14), firstShow))
        assertFalse(RisalaAnnouncementPolicy.isEligibleDay(manual, pktMillis(15), firstShow))
    }

    @Test
    fun risalaShowsOnceADayThenStopsAfterMonday() {
        val main = risalaMain()
        val reminder = risalaReminder()
        val user = "user1"
        // Jumma: shows once; second check same day blocked.
        assertTrue(
            AnnouncementFrequencyStore.isEligibleToShow(context, user, main, pktMillis(11, 11))
        )
        AnnouncementFrequencyStore.recordShown(context, user, main, pktMillis(11, 11))
        assertFalse(
            AnnouncementFrequencyStore.isEligibleToShow(context, user, main, pktMillis(11, 20))
        )
        // Hafta: reminder doc must not repeat the day the main
        // doc already showed; main shows once, then both blocked.
        assertTrue(
            AnnouncementFrequencyStore.isEligibleToShow(context, user, main, pktMillis(12, 9))
        )
        AnnouncementFrequencyStore.recordShown(context, user, main, pktMillis(12, 9))
        assertFalse(
            AnnouncementFrequencyStore.isEligibleToShow(context, user, reminder, pktMillis(12, 15))
        )
        assertFalse(
            AnnouncementFrequencyStore.isEligibleToShow(context, user, main, pktMillis(12, 21))
        )
        // Itwaar + Somwaar: one show each.
        assertTrue(
            AnnouncementFrequencyStore.isEligibleToShow(context, user, reminder, pktMillis(13, 9))
        )
        AnnouncementFrequencyStore.recordPushShown(context, user, reminder, pktMillis(13, 9))
        assertFalse(
            AnnouncementFrequencyStore.isEligibleToShow(context, user, main, pktMillis(13, 20))
        )
        assertTrue(
            AnnouncementFrequencyStore.isEligibleToShow(context, user, main, pktMillis(14, 9))
        )
        AnnouncementFrequencyStore.recordShown(context, user, main, pktMillis(14, 9))
        // Mangal: band for both docs, push included.
        assertFalse(
            AnnouncementFrequencyStore.isEligibleToShow(context, user, main, pktMillis(15, 9))
        )
        assertFalse(
            AnnouncementFrequencyStore.isEligibleForPush(context, user, reminder, pktMillis(15, 9))
        )
    }

    @Test
    fun risalaDownloadTapEndsFamily() {
        val main = risalaMain()
        val user = "user1"
        AnnouncementFrequencyStore.recordShown(context, user, main, pktMillis(11, 11))
        AnnouncementFrequencyStore.markActedOn(
            context, user, main.id,
            actedOnVersionMillis = main.updatedAtMillis,
            nowMillis = pktMillis(11, 11)
        )
        assertFalse(
            AnnouncementFrequencyStore.isEligibleToShow(
                context, user, risalaReminder(), pktMillis(12, 9)
            )
        )
    }

    @Test
    fun risalaTrayTapFromMangalRefusedWithoutTombstone() {
        val refusal = AnnouncementFrequencyStore.directTapRefusal(
            announcement = risalaMain(),
            nowMillis = pktMillis(15, 9)
        )
        assertEquals(
            AnnouncementFrequencyStore.DirectTapRefusal.WINDOW_CLOSED,
            refusal
        )
        assertFalse(AnnouncementFrequencyStore.directTapShouldTombstone(refusal))
        // Somwaar tap still opens (Download button reachable).
        assertEquals(
            AnnouncementFrequencyStore.DirectTapRefusal.NONE,
            AnnouncementFrequencyStore.directTapRefusal(
                announcement = risalaMain(),
                nowMillis = pktMillis(14, 9)
            )
        )
    }

    @Test
    fun risalaDownloadTapOnReminderEndsMainToo() {
        val reminder = risalaReminder()
        val user = "user1"
        AnnouncementFrequencyStore.recordShown(context, user, reminder, pktMillis(12, 9))
        AnnouncementFrequencyStore.markActedOn(
            context, user, reminder.id,
            actedOnVersionMillis = reminder.updatedAtMillis,
            nowMillis = pktMillis(12, 9)
        )
        // Next day the MAIN doc must not resurrect the booklet.
        assertFalse(
            AnnouncementFrequencyStore.isEligibleToShow(
                context, user, risalaMain(), pktMillis(13, 9)
            )
        )
    }

    @Test
    fun pushAloneDoesNotRefuseTrayTap_popupShowDoes() {
        val item = AnnouncementItem(
            id = "ann_push_tap",
            title = "Update",
            body = "x",
            startAtMillis = pktMillis(11),
            endAtMillis = pktMillis(18),
            updatedAtMillis = pktMillis(11)
        )
        val user = "user1"
        // Push posted: auto popup is done (show-once), but the
        // tray tap must still open it once — button reachable.
        AnnouncementFrequencyStore.recordPushShown(context, user, item, pktMillis(11, 11))
        assertFalse(
            AnnouncementFrequencyStore.isEligibleToShow(context, user, item, pktMillis(11, 20))
        )
        assertFalse(AnnouncementFrequencyStore.hasShownVersion(context, user, item))
        // Tray-tap direct show stamps the popup: next tap refused.
        AnnouncementFrequencyStore.recordVersionSeen(context, user, item)
        assertTrue(AnnouncementFrequencyStore.hasShownVersion(context, user, item))
        // An edit is a new version: tap allowed again.
        val edited = item.copy(updatedAtMillis = pktMillis(12, 8))
        assertFalse(AnnouncementFrequencyStore.hasShownVersion(context, user, edited))
    }

    @Test
    fun normalAnnouncementShowsOncePerVersion() {
        val item = AnnouncementItem(
            id = "ann_normal",
            title = "Update",
            body = "x",
            startAtMillis = pktMillis(11),
            endAtMillis = pktMillis(18),
            updatedAtMillis = pktMillis(11)
        )
        val user = "user1"
        assertTrue(
            AnnouncementFrequencyStore.isEligibleToShow(context, user, item, pktMillis(11, 11))
        )
        AnnouncementFrequencyStore.recordShown(context, user, item, pktMillis(11, 11))
        // Dismiss + reopen later the same day / next day: no repeat.
        AnnouncementFrequencyStore.markDismissed(context, user, item.id, pktMillis(11, 11))
        assertFalse(
            AnnouncementFrequencyStore.isEligibleToShow(context, user, item, pktMillis(11, 20))
        )
        assertFalse(
            AnnouncementFrequencyStore.isEligibleToShow(context, user, item, pktMillis(12, 9))
        )
        assertFalse(
            AnnouncementFrequencyStore.isEligibleForPush(context, user, item, pktMillis(12, 9))
        )
        // Tray tap after the show: already shown.
        assertTrue(AnnouncementFrequencyStore.hasShownVersion(context, user, item))
        // An edit is a new version: shows once again, then stops.
        val edited = item.copy(updatedAtMillis = pktMillis(12, 8))
        assertTrue(
            AnnouncementFrequencyStore.isEligibleToShow(context, user, edited, pktMillis(12, 9))
        )
        AnnouncementFrequencyStore.recordShown(context, user, edited, pktMillis(12, 9))
        assertFalse(
            AnnouncementFrequencyStore.isEligibleToShow(context, user, edited, pktMillis(12, 20))
        )
    }
}
