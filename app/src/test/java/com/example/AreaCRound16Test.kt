package com.example

import android.content.Context
import android.content.Intent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementAction
import com.example.announcements.AnnouncementNotificationHelper
import com.example.announcements.AnnouncementParser
import com.example.announcements.announcementPendingIntentData
import com.example.announcements.announcementTrayTag
import com.example.announcements.isValidHttpUrlWithHost
import com.example.announcements.legacyAnnouncementTrayNotificationId
import com.example.data.local.AppDatabase
import com.example.data.local.normalizeBookVolume
import com.example.qa.BookRepository
import com.example.qa.GeminiBookSuggest
import com.example.qa.LocalDataSync
import com.example.qa.QaRepository
import com.example.qa.remainingTimeoutMillis
import com.example.qa.runCatchingCancellable
import com.example.ui.BootstrapRetryAction
import com.example.ui.bootstrapRetryAction
import com.example.announcements.cappedPastDayActivityMillis
import com.example.ui.components.announcementUrlFieldError
import com.example.ui.components.buildLinkifiedAnnouncementBody
import com.example.ui.directTapFailureMessage
import com.example.ui.directTapShouldRetry
import com.example.announcements.isValidAudienceDateKey
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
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

// Round 16 Area C regression tests.
// Structural (not directly testable here): the P1 compile fix
// (timeoutMs -> 4_000L in clearPushMarkerIfPresent) is proven
// by compilation; the resumable-download refresh/re-arm and
// the widened Firestore scope queries run against live
// sockets/Firestore — their pure rules (resumeOffset,
// remainingTimeoutMillis, truthy tombstone parsing) are
// asserted below. Tray/alarm PendingIntent identity is
// asserted through the tag/data-URI builders every post,
// cancel and alarm site now routes through.
@RunWith(RobolectricTestRunner::class)
class AreaCRound16Test {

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
    }

    @After
    fun tearDown() {
        db.close()
    }

    // P2-1: the resume offset is read fresh from the part
    // file — partial progress after a thrown attempt resumes
    // exactly there; missing/over-long parts restart.
    @Test
    fun resumeOffsetRefreshesFromPartFile() {
        assertEquals(0L, LocalDataSync.resumeOffset(false, 500L, 1_000L))
        assertEquals(0L, LocalDataSync.resumeOffset(true, 0L, 1_000L))
        assertEquals(500L, LocalDataSync.resumeOffset(true, 500L, 1_000L))
        // Complete part: the 416 branch verifies it.
        assertEquals(1_000L, LocalDataSync.resumeOffset(true, 1_000L, 1_000L))
        assertEquals(0L, LocalDataSync.resumeOffset(true, 1_001L, 1_000L))
        assertEquals(0L, LocalDataSync.resumeOffset(true, -1L, 1_000L))
    }

    // P3-1: a 60s read cap is re-armed to the time LEFT to
    // the pass deadline, never past it, never 0 (infinite).
    @Test
    fun deadlineCapsBlockingTimeout() {
        val deadline = 100_000L
        assertEquals(60_000, remainingTimeoutMillis(deadline, 0L, 60_000))
        assertEquals(5_000, remainingTimeoutMillis(deadline, 95_000L, 60_000))
        assertEquals(1, remainingTimeoutMillis(deadline, 100_000L, 60_000))
        assertEquals(1, remainingTimeoutMillis(deadline, 160_000L, 60_000))
    }

    // P3-2: Urdu digits fold to ASCII in Ask tokens, and
    // synonyms collapse BEFORE the 10-token cap.
    @Test
    fun askTokenizerUrduDigitsAndDistinctAfterNormalize() {
        val repo = QaRepository(context, db)
        assertEquals(listOf("5", "nhr"), repo.tokenize("۵ nehry"))
        assertEquals(listOf("55"), repo.tokenize("۵۵"))
        assertEquals("5", repo.normalizeToken("۵"))
        val tokens = repo.tokenize(
            "paanch five ۵ durood fazilat namaz roza zakat hajj quran hadees seerat"
        )
        assertEquals(10, tokens.size)
        assertEquals(1, tokens.count { it == "5" })
        assertTrue("srt" in tokens)
    }

    // P3-3: a bare single digit is a book volume; darja/year
    // numbers and calendar years are not.
    @Test
    fun bookBareSingleDigitVolume() {
        val repo = BookRepository(context, db)
        assertTrue("2" in repo.tokenize("bahar shariat 2"))
        assertTrue("3" in repo.tokenize("hidayah ۳"))
        assertEquals(2, repo.requestedVolume("bahar e shariat 2"))
        assertEquals(3, repo.requestedVolume("hidayah ۳"))
        assertEquals(2, repo.requestedVolume("bahar e shariat jild 2"))
        assertNull(repo.requestedVolume("saal 3 notes"))
        assertNull(repo.requestedVolume("class 5"))
        assertNull(repo.requestedVolume("bahar 2024"))
        assertNull(repo.requestedVolume("2"))
        assertNull(repo.requestedVolume("hidayah"))
        // The digit is not a book-name token for the gate.
        assertEquals(
            listOf("bahar"),
            repo.parseSmartFilters("bahar notes 2", "notes").bookTokens
        )
    }

    // P3-4: Urdu-digit volumes judge numeric on the
    // normalized form — out-of-range drops, valid folds.
    @Test
    fun urduVolumeLooksNumericNormalized() {
        assertNull(normalizeBookVolume("۹۹۹۹"))
        assertNull(normalizeBookVolume("جلد ۹۹۹۹"))
        assertNull(normalizeBookVolume("9999"))
        assertEquals("2", normalizeBookVolume("۲"))
        assertEquals("2", normalizeBookVolume("جلد ۲"))
        // Round 33 Area C (P4-1): an ordinal-word volume
        // canonicalizes like its digits.
        assertEquals("1", normalizeBookVolume("حصہ اول"))
    }

    // P3-5: blank/invalid primaries never shadow aliases —
    // title/body/image/button/timestamp/cap/boolean, FCM id,
    // and tray-intent extras.
    @Test
    fun parserBlankAliasDoesNotShadow() {
        val item = AnnouncementParser.parseAnnouncementDocument(
            id = "a1",
            data = mapOf(
                "title" to "",
                "heading" to "Real Title",
                "body" to "  ",
                "message" to "Real Body",
                "imageUrl" to "http://example.com/banner.png",
                "image_url" to "https://example.com/banner.png",
                "button" to mapOf(
                    "text" to "",
                    "label" to "Join",
                    "action" to "",
                    "type" to "link",
                    "url" to "",
                    "link" to "https://example.com/join"
                ),
                "scheduledAt" to "",
                "scheduledAtMillis" to now + day,
                "maxShowsPerDay" to "",
                "max_shows_per_day" to "2",
                "isUrgent" to "",
                "urgent" to true,
                "showOnce" to "",
                "show_once" to "yes"
            ),
            allowInactiveOrExpired = true
        )
        assertEquals("Real Title", item?.title)
        assertEquals("Real Body", item?.body)
        assertEquals("https://example.com/banner.png", item?.imageUrl)
        assertEquals("Join", item?.buttonText)
        assertEquals(AnnouncementAction.LINK, item?.buttonAction)
        assertEquals("https://example.com/join", item?.buttonUrl)
        assertEquals(now + day, item?.scheduledAtMillis)
        assertEquals(2, item?.maxShowsPerDay)
        assertEquals(true, item?.isUrgent)
        assertEquals(true, item?.showOnce)

        val fcm = AnnouncementParser.parseFromFcmData(
            messageId = "m1",
            notificationTitle = null,
            notificationBody = null,
            data = mapOf(
                "announcementId" to "",
                "id" to "a9",
                "title" to "T",
                "body" to "B"
            )
        )
        assertEquals("a9", fcm?.id)

        val intent = Intent().apply {
            putExtra(AnnouncementNotificationHelper.EXTRA_ANNOUNCEMENT_ID, "")
            putExtra("id", "a7")
            putExtra(AnnouncementNotificationHelper.EXTRA_ANNOUNCEMENT_TITLE, "")
            putExtra("title", "Tray Title")
            putExtra(AnnouncementNotificationHelper.EXTRA_ANNOUNCEMENT_URL, "http://example.com/x")
            putExtra("link", "https://example.com/x")
        }
        val request = AnnouncementNotificationHelper
            .extractLaunchRequestFromIntent(intent)
        assertEquals("a7", request?.announcementId)
        assertEquals("Tray Title", request?.fallbackTitle)
        assertEquals("https://example.com/x", request?.fallbackUrl)
    }

    // P3-6: strict https, no userinfo — validator, parser and
    // body linkify all agree.
    @Test
    fun announcementUrlStrictHttpsNoUserinfo() {
        assertTrue(isValidHttpUrlWithHost("https://example.com/x"))
        assertFalse(isValidHttpUrlWithHost("http://example.com/x"))
        assertFalse(isValidHttpUrlWithHost("https://trusted.example@evil.example/x"))
        assertFalse(isValidHttpUrlWithHost("https://user:pass@example.com/x"))
        assertFalse(isValidHttpUrlWithHost("https://"))
        assertFalse(isValidHttpUrlWithHost("https://exa mple.com"))
        assertFalse(isValidHttpUrlWithHost(""))

        val linkified = buildLinkifiedAnnouncementBody(
            "a http://example.com/old b https://trusted.example@evil.example c " +
                "https://example.com/good."
        )
        val annotations = linkified.getLinkAnnotations(0, linkified.length)
        assertEquals(1, annotations.size)
        assertEquals(
            "https://example.com/good",
            (annotations.first().item as androidx.compose.ui.text.LinkAnnotation.Url).url
        )
    }

    // P3-7: malformed/future dateKeys never count as past
    // activity; a real past day caps at its own end.
    @Test
    fun audienceMalformedDateKeySkippedAndCapped() {
        val today = "2026-12-15"
        assertTrue(isValidAudienceDateKey("2026-12-14", today))
        assertTrue(isValidAudienceDateKey(today, today))
        assertFalse(isValidAudienceDateKey("2026-12-16", today))
        assertFalse(isValidAudienceDateKey("2026-13-45", today))
        assertFalse(isValidAudienceDateKey("abc", today))
        assertFalse(isValidAudienceDateKey("2026-1-5", today))
        assertFalse(isValidAudienceDateKey("", today))

        val zone = ZoneId.of("Asia/Karachi")
        assertNull(cappedPastDayActivityMillis("2026-13-45", now, zone))
        assertNull(cappedPastDayActivityMillis("abc", now, zone))
        val capped = cappedPastDayActivityMillis("2026-12-10", now, zone)
        assertTrue(capped != null && capped < now)
        // updatedAt inside the day stands as-is.
        val dayStart = java.time.LocalDate.parse("2026-12-10")
            .atStartOfDay(zone).toInstant().toEpochMilli()
        assertEquals(
            dayStart + 3_600_000L,
            cappedPastDayActivityMillis("2026-12-10", dayStart + 3_600_000L, zone)
        )
    }

    // P3-8: a stale-token retry job is replaced, a same-token
    // job is kept, no job starts.
    @Test
    fun bootstrapRetryTokenReplace() {
        assertEquals(
            BootstrapRetryAction.START,
            bootstrapRetryAction(jobActive = false, activeToken = 1L, expectedToken = 2L)
        )
        assertEquals(
            BootstrapRetryAction.KEEP,
            bootstrapRetryAction(jobActive = true, activeToken = 2L, expectedToken = 2L)
        )
        assertEquals(
            BootstrapRetryAction.REPLACE,
            bootstrapRetryAction(jobActive = true, activeToken = 1L, expectedToken = 2L)
        )
    }

    // P3-9: truthy tombstone forms parse as deleted (the
    // widened whereIn scope asks for exactly these forms);
    // recognised false forms stay live.
    @Test
    fun tombstoneTruthyForms() {
        for (value in listOf<Any>(true, 1, 1L, "true", "TRUE", "yes", "on", "1", "deleted")) {
            assertTrue(
                "deleted=$value",
                AnnouncementParser.isDeletedDocument(mapOf("deleted" to value))
            )
        }
        for (value in listOf<Any>(false, 0, "false", "no", "off", "")) {
            assertFalse(
                "deleted=$value",
                AnnouncementParser.isDeletedDocument(mapOf("deleted" to value))
            )
        }
        assertFalse(AnnouncementParser.isDeletedDocument(mapOf("title" to "T")))
        assertFalse(AnnouncementParser.isDeletedDocument(null))
    }

    // P3-10: retry whenever nothing showable is on screen;
    // feedback owed unless the optimistic copy stays up with
    // no queued action dropped.
    @Test
    fun directTapRetryAndFeedback() {
        assertTrue(directTapShouldRetry(optimisticShown = false))
        assertFalse(directTapShouldRetry(optimisticShown = true))
        assertTrue(
            directTapFailureMessage(
                optimisticShown = false, hasQueuedAction = false
            ) != null
        )
        assertTrue(
            directTapFailureMessage(
                optimisticShown = true, hasQueuedAction = true
            ) != null
        )
        assertNull(
            directTapFailureMessage(
                optimisticShown = true, hasQueuedAction = false
            )
        )
    }

    // P3-11: runCatchingCancellable rethrows cancellation,
    // still soft-fails real errors.
    @Test
    fun cancellableWrapRethrowsCancellation() = runBlocking {
        var rethrown = false
        try {
            runCatchingCancellable<Unit> { throw CancellationException("stop") }
        } catch (_: CancellationException) {
            rethrown = true
        }
        assertTrue(rethrown)
        val soft = runCatchingCancellable<Unit> {
            throw IllegalStateException("boom")
        }
        assertTrue(soft.isFailure)
    }

    // P3-12: edit mode never validates hidden preserved
    // link/image; create mode validates under strict https.
    @Test
    fun editDialogSkipsHiddenPreservedValidation() {
        assertNull(
            announcementUrlFieldError(
                isEdit = true, isLinkType = true,
                cleanLink = "http://example.com/old",
                cleanImage = "http://example.com/old.png"
            )
        )
        assertTrue(
            announcementUrlFieldError(
                isEdit = false, isLinkType = true,
                cleanLink = "http://example.com/old", cleanImage = ""
            ) != null
        )
        assertTrue(
            announcementUrlFieldError(
                isEdit = false, isLinkType = false,
                cleanLink = "", cleanImage = "https://trusted@evil.example/x.png"
            ) != null
        )
        assertNull(
            announcementUrlFieldError(
                isEdit = false, isLinkType = true,
                cleanLink = "https://example.com/join",
                cleanImage = "https://example.com/banner.png"
            )
        )
    }

    // P3-13: every Gemini part's text concatenates in order;
    // null/missing text contributes nothing.
    @Test
    fun geminiPartsConcat() {
        val parts = JSONArray()
            .put(JSONObject().put("text", "[\"Bahar"))
            .put(JSONObject().put("text", "-e-Shariat\""))
            .put(JSONObject().put("text", JSONObject.NULL))
            .put(JSONObject())
            .put(JSONObject().put("text", "]"))
        assertEquals(
            "[\"Bahar-e-Shariat\"]",
            GeminiBookSuggest.concatGeminiPartsText(parts)
        )
        assertEquals("", GeminiBookSuggest.concatGeminiPartsText(null))
        assertEquals("", GeminiBookSuggest.concatGeminiPartsText(JSONArray()))
    }

    // P3-14: hash-colliding ids ("Aa"/"BB" share a hashCode)
    // keep distinct tray tags and PendingIntent data URIs,
    // while the legacy tray id still collides (cancel path).
    @Test
    fun hashIdentityWidened() {
        assertEquals("Aa".hashCode(), "BB".hashCode())
        assertEquals(
            legacyAnnouncementTrayNotificationId("Aa"),
            legacyAnnouncementTrayNotificationId("BB")
        )
        assertNotEquals(announcementTrayTag("Aa"), announcementTrayTag("BB"))
        assertNotEquals(
            announcementPendingIntentData("alarm", "Aa"),
            announcementPendingIntentData("alarm", "BB")
        )
        assertNotEquals(
            announcementPendingIntentData("alarm", "a1"),
            announcementPendingIntentData("launch", "a1")
        )
        val encoded = announcementPendingIntentData("launch", "a/b c:d")
        assertTrue(encoded.startsWith("onecrore-announcement://launch/"))
        assertFalse(encoded.contains(" "))
        assertEquals(
            announcementPendingIntentData("alarm", "a1"),
            announcementPendingIntentData("alarm", "a1")
        )
    }
}
