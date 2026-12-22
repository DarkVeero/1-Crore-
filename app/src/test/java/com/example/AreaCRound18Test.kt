package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementAction
import com.example.announcements.AnnouncementAudience
import com.example.announcements.AnnouncementHistoryEntry
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementParser
import com.example.announcements.MilestoneAnnouncementManager
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.data.local.deriveKeywordsNorm
import com.example.data.local.expandKeywordsNorm
import com.example.data.local.mergeKeywordsNorm
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.LocalDataSync
import com.example.qa.QaEntry
import com.example.qa.QaRepository
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 18 Area C regression tests.
// Structural (not directly testable here): the type-safe
// push-marker reads + per-item retry isolation
// (DuroodRepository, network-driven), the dispatch loop's
// per-item fresh now/audience + pre-post gate
// (AnnouncementScheduledDispatcher / helper, alarm- and
// download-driven), the dead-link tap guard
// (MainViewModel, flow-driven; hasActionButton is asserted
// below), and the honest copy/share toasts
// (AskQuestionDialog, clipboard/chooser-driven).
// Everything with a pure seam is asserted directly.
@RunWith(RobolectricTestRunner::class)
class AreaCRound18Test {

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
        AnnouncementHistoryStore.resetForTest(context)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun item(
        id: String = "a1",
        title: String = "T",
        cloudPublished: Boolean = true,
        needsRepush: Boolean = false,
        end: Long = now + day
    ) = AnnouncementItem(
        id = id, title = title, body = "B",
        startAtMillis = now - day, endAtMillis = end,
        updatedAtMillis = now - day,
        cloudPublished = cloudPublished,
        needsRepush = needsRepush
    )

    private fun entry(
        announcement: AnnouncementItem,
        recordedAt: Long = now
    ) = AnnouncementHistoryEntry(
        announcement = announcement,
        recordedAtMillis = recordedAt,
        status = AnnouncementHistoryStore.STATUS_SHOWN
    )

    // P2-1: pending history is kept only while truly
    // unpublished and unexpired; a cloud copy wins (content
    // and cleared flags); expiry prunes pending too.
    @Test
    fun historyPendingCloudWinsAndExpiryApplies() {
        val pending = entry(
            item(id = "p1", title = "Old", cloudPublished = false)
        )
        val cloudCopy = item(id = "p1", title = "Corrected")
        val merged = AnnouncementHistoryStore
            .mergeWithCloudAnnouncements(
                localEntries = listOf(pending),
                cloudAnnouncements = listOf(cloudCopy),
                nowMillis = now
            )
        assertEquals(1, merged.size)
        assertEquals("Corrected", merged[0].announcement.title)
        assertFalse(merged[0].announcement.isPendingWork)
        assertEquals(
            AnnouncementHistoryStore.STATUS_SHOWN, merged[0].status
        )

        // Unpublished + unexpired: kept verbatim.
        val kept = AnnouncementHistoryStore
            .mergeWithCloudAnnouncements(
                localEntries = listOf(pending),
                cloudAnnouncements = emptyList(),
                nowMillis = now
            )
        assertEquals(listOf("p1"), kept.map { it.announcement.id })
        assertTrue(kept[0].announcement.isPendingWork)

        // Expired pending: pruned with and without cloud.
        val expiredPending = entry(
            item(
                id = "p2", cloudPublished = false, end = now - day
            )
        )
        assertTrue(
            AnnouncementHistoryStore.mergeWithCloudAnnouncements(
                localEntries = listOf(expiredPending),
                cloudAnnouncements = emptyList(),
                nowMillis = now
            ).isEmpty()
        )
        assertTrue(
            AnnouncementHistoryStore.mergeWithCloudAnnouncements(
                localEntries = listOf(expiredPending),
                cloudAnnouncements = null,
                nowMillis = now
            ).isEmpty()
        )
        // Pending whose cloud copy has expired: pruned.
        assertTrue(
            AnnouncementHistoryStore.mergeWithCloudAnnouncements(
                localEntries = listOf(
                    entry(item(id = "p3", needsRepush = true))
                ),
                cloudAnnouncements = listOf(
                    item(id = "p3", end = now - day)
                ),
                nowMillis = now
            ).isEmpty()
        )
    }

    // P2-2: a merge write deletes every parser alias, so a
    // cleared image/button/schedule/audience cannot
    // resurrect; canonical values still write.
    @Test
    fun mergeWriteDeletesAllAliases() {
        val map = AnnouncementItem(
            id = "a1", title = "T", body = "B",
            startAtMillis = now - day, endAtMillis = now + day,
            targetAudience = AnnouncementAudience.ALL
        ).toFirestoreMap(nowMillis = now)
        assertEquals("all", map["targetAudience"])
        listOf(
            "heading", "message", "description",
            "image_url", "pictureUrl", "picture_url",
            "bannerUrl", "banner_url", "image",
            "button_text", "button_action", "action",
            "button_url", "linkUrl", "url", "link",
            "scheduled_at", "sendAt", "send_at",
            "start_at", "end_at",
            "max_shows_per_day", "max_shows_per_week",
            "target_audience", "audience", "targeting",
            "targetType", "target_type",
            "inactive_days", "inactiveDaysThreshold",
            "inactive_days_threshold",
            "urgent", "is_urgent", "show_once",
            "isActive", "enabled", "updated_at"
        ).forEach { alias ->
            assertTrue(alias, map[alias] is FieldValue)
        }

        // Nested button aliases delete too.
        val withButton = AnnouncementItem(
            id = "a1", title = "T", body = "B",
            buttonText = "Join",
            buttonAction = AnnouncementAction.LINK,
            buttonUrl = "https://example.com/join",
            startAtMillis = now - day, endAtMillis = now + day
        ).toFirestoreMap(nowMillis = now)
        @Suppress("UNCHECKED_CAST")
        val button = withButton["button"] as Map<String, Any?>
        assertTrue(button["label"] is FieldValue)
        assertTrue(button["type"] is FieldValue)
        assertTrue(button["link"] is FieldValue)
        assertEquals("https://example.com/join", button["url"])

        // A no-stamp retry write keeps updated_at (it may be
        // the doc's only version stamp).
        val retry = item().toFirestoreMap(
            nowMillis = now, stampUpdatedAt = false
        )
        assertFalse(retry.containsKey("updated_at"))
        assertTrue(retry["audience"] is FieldValue)
    }

    // P3-1: a preserved pre-policy http link/image survives
    // parse + local round-trip + merge write, but is never
    // an openable button; other schemes still drop.
    @Test
    fun preservedHttpLinkStoredNotOpenable() {
        val parsed = AnnouncementParser.parseAnnouncementDocument(
            id = "a1",
            data = mapOf(
                "title" to "T", "body" to "B",
                "imageUrl" to "http://example.com/banner.png",
                "buttonText" to "Join",
                "buttonAction" to "link",
                "buttonUrl" to "http://example.com/join",
                "startAtMillis" to now - day,
                "endAtMillis" to now + day
            ),
            allowInactiveOrExpired = true
        )!!
        assertEquals("http://example.com/join", parsed.buttonUrl)
        assertEquals(
            "http://example.com/banner.png", parsed.imageUrl
        )
        assertTrue(parsed.hasStoredButton)
        assertFalse(parsed.hasActionButton)

        // Local JSON round-trip preserves it.
        val reloaded = AnnouncementItem.fromJsonObject(
            parsed.toJsonObject()
        )!!
        assertEquals("http://example.com/join", reloaded.buttonUrl)
        assertFalse(reloaded.hasActionButton)

        // The merge write writes it back, not deletes it.
        val map = parsed.toFirestoreMap(nowMillis = now)
        assertEquals("http://example.com/join", map["buttonUrl"])
        assertEquals(
            "http://example.com/banner.png", map["imageUrl"]
        )

        // A valid https alias still wins over the http one.
        val httpsWins = AnnouncementParser
            .parseAnnouncementDocument(
                id = "a1",
                data = mapOf(
                    "title" to "T", "body" to "B",
                    "buttonText" to "Join",
                    "buttonAction" to "link",
                    "buttonUrl" to "http://example.com/old",
                    "linkUrl" to "https://example.com/new",
                    "startAtMillis" to now - day,
                    "endAtMillis" to now + day
                ),
                allowInactiveOrExpired = true
            )!!
        assertEquals("https://example.com/new", httpsWins.buttonUrl)
        assertTrue(httpsWins.hasActionButton)

        // Non-http schemes are dropped, never preserved.
        val dropped = AnnouncementParser.parseAnnouncementDocument(
            id = "a1",
            data = mapOf(
                "title" to "T", "body" to "B",
                "buttonText" to "Join",
                "buttonAction" to "link",
                "buttonUrl" to "javascript:alert(1)",
                "startAtMillis" to now - day,
                "endAtMillis" to now + day
            ),
            allowInactiveOrExpired = true
        )!!
        assertEquals(null, dropped.buttonUrl)
        assertFalse(dropped.hasActionButton)
    }

    // P3-2: scoped fetch covers open-ended malformed ends
    // (0 / negative / bool / explicit null) per end field.
    @Test
    fun scopedFetchCoversOpenEndedMalformedEnds() {
        val repo = DuroodRepository(
            localDb = db,
            firestore = FirebaseFirestore.getInstance(),
            auth = FirebaseAuth.getInstance()
        )
        val specs = repo.announcementScopeQueries(now)
        listOf("endAtMillis", "endAt", "end_at").forEach { field ->
            assertTrue(
                field,
                specs.any {
                    it.field == field &&
                        it.upperBoundInclusive == 0L
                }
            )
        }
        // The parser side: Round 29 Area C superseded the
        // open-ended-malformed reading — an explicit
        // present-but-non-positive/malformed end is now
        // expired (0), fail closed; only an absent (null)
        // end stays open-ended. The scoped fetch above
        // still covers those docs so the parser sees and
        // expires them.
        listOf<Any?>(0L, -5L, true, false).forEach { raw ->
            val parsed = AnnouncementParser
                .parseAnnouncementDocument(
                    id = "a1",
                    data = mapOf(
                        "title" to "T", "body" to "B",
                        "startAtMillis" to now - day,
                        "endAtMillis" to raw
                    ),
                    allowInactiveOrExpired = true
                )
            assertEquals(0L, parsed?.endAtMillis)
        }
        val absent = AnnouncementParser
            .parseAnnouncementDocument(
                id = "a1",
                data = mapOf(
                    "title" to "T", "body" to "B",
                    "startAtMillis" to now - day,
                    "endAtMillis" to null
                ),
                allowInactiveOrExpired = true
            )
        assertEquals(Long.MAX_VALUE, absent?.endAtMillis)
    }

    // P3-3: one fazilat keyword returns the Durood entry;
    // ordinary Q&A keeps the two-signal floor.
    @Test
    fun duroodSingleFazilatKeywordScores() {
        val repo = QaRepository(context, db)
        val durood = QaEntry(
            id = "d1",
            question = "Durood-e-Taj",
            answer = "A",
            title = "Durood-e-Taj",
            category = LocalDataSync.DUROOD_CATEGORY,
            keywordsNorm = listOf("khwb", "drd", "tj")
        )
        val qa = QaEntry(
            id = "q1",
            question = "Khwab ki tabeer",
            answer = "A",
            title = "Tabeer",
            category = "Madani Muzakra",
            keywordsNorm = listOf("khwb")
        )
        // Two content tokens: "wala" is a stopword, so
        // "khwab wala" tokenized to one token and the
        // Q&A's own question word passed the one-token
        // floor. "khwab ziyarat" keeps the ordinary
        // Q&A under the two-signal floor while the
        // Durood's single fazilat keyword still scores.
        val scored = repo.scoreQaEntries(
            listOf(durood, qa), repo.tokenize("khwab ziyarat")
        )
        assertEquals(listOf("d1"), scored.map { it.first.id })
    }

    // P3-4: phrases expand to singles; derivation merges
    // keywords + fallback (name-only keywords no longer
    // suppress fazilat/title words); import carries them.
    @Test
    fun keywordsNormPhrasesExpandAndSourcesMerge() {
        // Round 31 Area C (P3-2): filler ("mein"/"mn")
        // never derives into the stored norm/fetch
        // text — the phrase expands to its content
        // singles only.
        assertEquals(
            listOf("khwb", "zyrt"),
            expandKeywordsNorm(listOf("khwab mein ziyarat"))
        )
        val derived = deriveKeywordsNorm(
            listOf("durood taj"),
            listOf("khwab mein ziyarat shifa")
        )
        assertTrue("drd" in derived)
        assertTrue("khwb" in derived)
        assertTrue("shf" in derived)

        val merged = mergeKeywordsNorm(
            listOf("khwab mein ziyarat"),
            listOf("durood"),
            listOf("rizq")
        )
        assertTrue("khwb" in merged)
        assertTrue("drd" in merged)
        assertTrue("rzq" in merged)

        // Durood import: fazilat words reach the fetch text
        // even with name-only keywords.
        val duroodRows = LocalDataSync.parseDuroodArray(
            JSONArray(
                """[{"id":"d1","nameUr":"درود تاج",""" +
                    """"nameRoman":"Durood Taj",""" +
                    """"fazilatUr":"khwab mein ziyarat shifa",""" +
                    """"keywords":["durood taj"]}]"""
            )
        )
        assertEquals(1, duroodRows.size)
        assertTrue(duroodRows[0].keywordsNormText.contains(" khwb "))
        assertTrue(duroodRows[0].keywordsNormText.contains(" shf "))

        // Q&A import: a phrase keywordsNorm expands.
        val qaRows = LocalDataSync.parseQaArray(
            JSONArray(
                """[{"id":"q1","question":"Q","answer":"A",""" +
                    """"title":"T","keywordsNorm":""" +
                    """["khwab mein ziyarat"]}]"""
            )
        )
        assertEquals(1, qaRows.size)
        assertTrue(qaRows[0].keywordsNormText.contains(" khwb "))
        assertTrue(qaRows[0].keywordsNormText.contains(" zyrt "))
    }

    // P3-6: duplicate ids dedup in the offline merge and in
    // the persisted history read/write.
    @Test
    fun historyDuplicateIdsDeduped() {
        val older = entry(item(id = "a1", title = "Old"), now - day)
        val newer = entry(item(id = "a1", title = "New"), now)
        val merged = AnnouncementHistoryStore
            .mergeWithCloudAnnouncements(
                localEntries = listOf(older, newer),
                cloudAnnouncements = null,
                nowMillis = now
            )
        assertEquals(1, merged.size)
        assertEquals("New", merged[0].announcement.title)

        AnnouncementHistoryStore.saveHistory(
            context, "u1", listOf(older, newer)
        )
        val read = AnnouncementHistoryStore
            .getHistoryNewestFirst(context, "u1")
        assertEquals(1, read.size)
        assertEquals("New", read[0].announcement.title)
    }

    // P3-7: calendar year matches as a whole token only.
    @Test
    fun calendarYearTokenBoundary() {
        val repo = BookRepository(context, db)
        assertTrue(repo.containsCalendarYear("Paper-2023", 2023))
        assertTrue(repo.containsCalendarYear("پیپر ۲۰۲۳", 2023))
        assertFalse(repo.containsCalendarYear("Paper 12023", 2023))
        assertFalse(repo.containsCalendarYear("Paper 20230", 2023))
        assertFalse(repo.containsCalendarYear("paper2023x", 2023))

        val filters = BookRepository.SmartFilters(
            calendarYear = 2023
        )
        assertFalse(
            repo.matchesFilters(
                BookEntry(
                    id = "b1", title = "Paper 12023",
                    keywords = listOf("20230")
                ),
                filters
            )
        )
        assertTrue(
            repo.matchesFilters(
                BookEntry(
                    id = "b2", title = "Paper",
                    keywords = listOf("paper 2023")
                ),
                filters
            )
        )
    }

    // P3-9: a no-id FCM push gets a deterministic content
    // id — redelivery dedups, different content differs.
    @Test
    fun fcmNoIdDeterministic() {
        val data = mapOf(
            "title" to "T", "body" to "B",
            "buttonUrl" to "https://example.com/join"
        )
        val first = AnnouncementParser.parseFromFcmData(
            messageId = null, notificationTitle = null,
            notificationBody = null, data = data
        )!!
        val redelivered = AnnouncementParser.parseFromFcmData(
            messageId = null, notificationTitle = null,
            notificationBody = null, data = data
        )!!
        assertEquals(first.id, redelivered.id)
        assertTrue(first.id.startsWith("push_"))

        val different = AnnouncementParser.parseFromFcmData(
            messageId = null, notificationTitle = null,
            notificationBody = null,
            data = data + ("body" to "Other")
        )!!
        assertNotEquals(first.id, different.id)
    }

    // Arabic airaab: the milestone body carries the owner
    // form exactly.
    @Test
    fun milestoneArabicOwnerForm() {
        val milestone = MilestoneAnnouncementManager
            .buildMilestoneAnnouncement(
                MilestoneAnnouncementManager.MILESTONE_TEN_LAKH,
                nowMillis = now
            )
        assertTrue(milestone.body.contains("مَاشَاءَ اللّٰهُ"))
    }
}
