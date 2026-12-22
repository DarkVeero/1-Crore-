package com.example

import android.app.AlarmManager
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementAudience
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementNotificationHelper
import com.example.announcements.AnnouncementParser
import com.example.announcements.AnnouncementScheduleStore
import com.example.announcements.AnnouncementScheduledDispatcher
import com.example.announcements.MAX_ANNOUNCEMENT_BODY_LENGTH
import com.example.announcements.MAX_ANNOUNCEMENT_BUTTON_LENGTH
import com.example.announcements.MAX_ANNOUNCEMENT_TITLE_LENGTH
import com.example.announcements.isValidHttpUrlWithHost
import com.example.announcements.parseVersionedIdEntry
import com.example.data.local.AppDatabase
import com.example.data.local.LocalBookEntity
import com.example.qa.MAX_CONFIG_INSTRUCTION_LENGTH
import com.example.qa.boundedConfigString
import com.example.qa.boundedConfigUrl
import com.example.qa.boundedWebsiteButtonText
import com.example.qa.truncateSurrogateSafe
import com.example.ui.components.MAX_ASK_QUERY_LENGTH
import com.example.ui.components.buildAnnouncementItemFromForm
import com.example.ui.components.isValidHttpUrl
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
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
import org.robolectric.Shadows

// Round 13 Area C regression tests.
// Structural (not directly testable here): QaConfig fetch
// timeout + single-flight/generation cache write + stamp
// after load (a live Firestore read cannot be hung/raced in
// Robolectric), the Ask field cap wiring and announcement
// card tap consumption (Compose interaction), the audience
// runCatchingCancellable wraps (cancellation injection into
// Room reads), the monotonic download deadline (wall-clock
// jumps), the midnight-retry date derivation (WorkManager
// delay is not observable here), and the Book AI final cap
// (private Gemini path — the take mirrors the keyword pass).
@RunWith(RobolectricTestRunner::class)
class AreaCRound13Test {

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

    // P3-11: truncation never splits a surrogate pair.
    @Test
    fun truncationIsSurrogateSafe() {
        val emoji = "a".repeat(39) + "\uD83D\uDE00" + "tail"
        val cut = emoji.truncateSurrogateSafe(40)
        assertEquals(39, cut.length)
        assertFalse(cut.last().isHighSurrogate())
        assertEquals("short", "short".truncateSurrogateSafe(40))
        assertEquals("", "abc".truncateSurrogateSafe(0))
        // Round 42 Area A F6: the pill span-judges —
        // past 40 reads absent (default), so no cut
        // can split the pair either.
        assertEquals(
            "Coming Soon", boundedWebsiteButtonText(emoji)
        )
    }

    // P3-2: QaConfig strings are bounded; an over-long URL is
    // dropped to the default, never truncated into a new link.
    @Test
    fun qaConfigStringsBounded() {
        // Round 42 Area A F6: a mega span takes the
        // default (span-judged, never trim+truncate
        // a mega cloud value whole).
        assertEquals(
            "d",
            boundedConfigString(
                "x".repeat(50_000), "d", MAX_CONFIG_INSTRUCTION_LENGTH
            )
        )
        assertEquals("d", boundedConfigString("  ", "d", 10))
        assertEquals("d", boundedConfigString(null, "d", 10))
        assertEquals(
            "https://example.com",
            boundedConfigUrl(" https://example.com ", "")
        )
        assertEquals("", boundedConfigUrl("https://e.com/" + "x".repeat(3_000), ""))
    }

    // P3-1: rows already on the phone (pre-normalization) read
    // back canonical, and the DAO equality/type queries match
    // padded/mixed-case stored values.
    @Test
    fun existingRowsNormalizedOnReadAndDao() = runBlocking {
        val row = LocalBookEntity(
            id = "b1", title = "Hidayah", type = " Notes ",
            source = " DawatEIslami ", downloadUrl = "https://example.com/h.pdf",
            darja = " Sadisa ", language = " UR "
        )
        val entry = row.toBookEntry()
        assertEquals("notes", entry.type)
        assertEquals("dawateislami", entry.source)
        assertEquals("Sadisa", entry.darja)
        assertEquals("ur", entry.language)
        // DI source keeps its stored direct link.
        assertEquals("https://example.com/h.pdf", entry.downloadUrl)

        db.localBookDao().insertAll(listOf(row))
        assertEquals(1, db.localBookDao().getByDarja("Sadisa", "notes", 30).size)
        assertEquals(1, db.localBookDao().countByType("notes"))
        assertEquals(0, db.localBookDao().countNonNotes())
        assertEquals(1, db.localBookDao().getByType("notes").size)
    }

    // P3-2/P3-11: the parser caps title/body/button and drops
    // host-less or over-long URLs.
    @Test
    fun parserCapsTextAndUrls() {
        val item = AnnouncementParser.parseAnnouncementDocument(
            id = "a1",
            data = mapOf(
                "title" to "t".repeat(500),
                "body" to "b".repeat(9_000),
                "buttonText" to "j".repeat(100),
                "buttonAction" to "link",
                "buttonUrl" to "https://",
                "imageUrl" to "https://example.com/" + "x".repeat(3_000)
            ),
            allowInactiveOrExpired = true
        )
        assertEquals(MAX_ANNOUNCEMENT_TITLE_LENGTH, item?.title?.length)
        assertEquals(MAX_ANNOUNCEMENT_BODY_LENGTH, item?.body?.length)
        // A LINK whose URL is dropped (host-less) takes
        // the whole button with it — action NONE, no
        // dead button text left behind. The button cap
        // itself is judged on the good item below.
        assertNull(item?.buttonText)
        assertEquals(
            com.example.announcements.AnnouncementAction.NONE,
            item?.buttonAction
        )
        assertNull(item?.buttonUrl)
        assertNull(item?.imageUrl)

        val good = AnnouncementParser.parseAnnouncementDocument(
            id = "a2",
            data = mapOf(
                "title" to "T", "body" to "B",
                "buttonText" to "j".repeat(100),
                "buttonAction" to "link",
                "buttonUrl" to "https://example.com/join",
                "imageUrl" to "https://example.com/banner.png"
            ),
            allowInactiveOrExpired = true
        )
        assertEquals(
            MAX_ANNOUNCEMENT_BUTTON_LENGTH, good?.buttonText?.length
        )
        assertEquals("https://example.com/join", good?.buttonUrl)
        assertEquals("https://example.com/banner.png", good?.imageUrl)
    }

    // P3-2/P3-11: the form builder caps too, and a link needs
    // a real host.
    @Test
    fun formCapsAndHostRequired() {
        assertFalse(isValidHttpUrl("https://"))
        assertFalse(isValidHttpUrl("https://exa mple.com"))
        assertFalse(isValidHttpUrlWithHost("http:///path"))
        assertTrue(isValidHttpUrl("https://example.com/x"))

        val item = buildAnnouncementItemFromForm(
            title = "t".repeat(500),
            body = "b".repeat(9_000),
            isLinkType = true,
            linkUrl = "https://example.com/join",
            buttonText = "j".repeat(100),
            imageUrl = null,
            targetAudience = AnnouncementAudience.ALL,
            inactiveDaysThreshold = 3,
            scheduledAtMillis = 0L,
            nowMillis = now
        )
        assertEquals(MAX_ANNOUNCEMENT_TITLE_LENGTH, item.title.length)
        assertEquals(MAX_ANNOUNCEMENT_BODY_LENGTH, item.body.length)
        assertEquals(MAX_ANNOUNCEMENT_BUTTON_LENGTH, item.buttonText?.length)
    }

    // P3-3: the Ask query cap constant the field/search use.
    @Test
    fun askQueryCap() {
        assertEquals(500, MAX_ASK_QUERY_LENGTH)
        assertEquals(
            500, "q".repeat(2_000).truncateSurrogateSafe(MAX_ASK_QUERY_LENGTH).length
        )
    }

    // P3-5: extreme timestamps clamp to 2020..2100, nanos are
    // bounded, sentinels survive, and the Firestore map's
    // start+7d cannot overflow.
    @Test
    fun extremeTimestampsClamped() {
        val min = AnnouncementParser.MIN_TIMESTAMP_MILLIS
        val max = AnnouncementParser.MAX_TIMESTAMP_MILLIS
        assertEquals(max, AnnouncementParser.parseTimestampMillis(Long.MAX_VALUE - 1, 0L))
        assertEquals(min, AnnouncementParser.parseTimestampMillis(12345L, 0L))
        assertEquals(0L, AnnouncementParser.parseTimestampMillis(0L, 0L))
        // Round 14 Area C (P3-1): the Long.MAX_VALUE sentinel
        // survives ONLY for the open-ended end field.
        assertEquals(
            Long.MAX_VALUE,
            AnnouncementParser.parseTimestampMillis(
                Long.MAX_VALUE, Long.MAX_VALUE, preserveOpenEnded = true
            )
        )
        assertEquals(
            max,
            AnnouncementParser.parseTimestampMillis(Long.MAX_VALUE, 0L)
        )
        assertEquals(
            max,
            AnnouncementParser.parseTimestampMillis(
                mapOf("seconds" to Long.MAX_VALUE / 2, "nanoseconds" to Long.MAX_VALUE),
                0L
            )
        )
        assertEquals(
            max,
            AnnouncementParser.parseTimestampMillis("2999-01-01T00:00:00Z", 0L)
        )
        assertEquals(0L, AnnouncementParser.parseTimestampMillis(
            mapOf("seconds" to 0L, "nanoseconds" to 5L), 0L
        ))

        val item = AnnouncementItem(
            id = "x", title = "T", body = "B",
            startAtMillis = Long.MAX_VALUE - 1,
            endAtMillis = Long.MAX_VALUE
        )
        val end = item.toFirestoreMap(nowMillis = now)["endAtMillis"] as Long
        assertTrue(end in min..max)
    }

    // P3-11: versioned entries parse from the last colon, so
    // colon-bearing ids keep their guard/tombstone.
    @Test
    fun colonIdsParseRobustly() {
        assertEquals("a:b" to 123L, parseVersionedIdEntry("a:b:123"))
        assertEquals("a:b" to null, parseVersionedIdEntry("a:b"))
        assertEquals("a" to 0L, parseVersionedIdEntry("a:0"))
        assertEquals("plain" to null, parseVersionedIdEntry("plain"))

        assertTrue(
            AnnouncementHistoryStore.isTombstoneBlocking(
                setOf("a:b:100"), "a:b", 100L
            )
        )
        assertFalse(
            AnnouncementHistoryStore.isTombstoneBlocking(
                setOf("a:b:100"), "a:b", 101L
            )
        )
        assertTrue(
            AnnouncementHistoryStore.isTombstoneBlocking(
                setOf("a:b"), "a:b", 999L
            )
        )

        AnnouncementScheduleStore.markPushDispatched(context, "a:b", 100L)
        assertTrue(AnnouncementScheduleStore.wasPushDispatched(context, "a:b", 100L))
        assertFalse(AnnouncementScheduleStore.wasPushDispatched(context, "a:b", 101L))
        assertFalse(AnnouncementScheduleStore.wasPushDispatched(context, "a", 100L))
    }

    // P3-7: reschedule removes a tombstoned copy and cancels
    // its already-armed alarm instead of only skipping it.
    @Test
    fun rescheduleRemovesTombstonedCopyAndAlarm() {
        AnnouncementScheduleStore.stampStoreOwner(context, "u_a")
        val item = AnnouncementItem(
            id = "del1", title = "T", body = "B",
            startAtMillis = now + day, endAtMillis = now + 2 * day,
            targetAudience = AnnouncementAudience.ALL,
            updatedAtMillis = now - day
        )
        AnnouncementScheduleStore.saveAnnouncement(context, item)
        AnnouncementScheduledDispatcher.reschedulePendingAnnouncements(context, now)
        assertTrue(scheduledAlarms().isNotEmpty())

        AnnouncementHistoryStore.removeAnnouncementById(context, "u_a", "del1")
        AnnouncementScheduledDispatcher.reschedulePendingAnnouncements(context, now)
        assertNull(AnnouncementScheduleStore.getAnnouncementById(context, "del1"))
        assertTrue(scheduledAlarms().isEmpty())
    }
}
