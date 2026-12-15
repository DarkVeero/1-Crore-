package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementAction
import com.example.announcements.AnnouncementAudience
import com.example.announcements.AnnouncementHistoryEntry
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.fcmRetractAnnouncementId
import com.example.announcements.isValidHttpUrlWithHost
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.data.local.deriveKeywordsNorm
import com.example.data.local.normalizeKeywords
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.LocalDataSync
import com.example.qa.QaEntry
import com.example.qa.QaRepository
import com.example.qa.parseAiEnabled
import com.example.ui.components.buildAnnouncementItemFromForm
import com.example.ui.screens.AK_QURBAT_ORDER_URL
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import java.net.URLDecoder
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 17 Area C regression tests.
// Structural (not directly testable here): the dispatch loop's
// per-item re-read (AnnouncementScheduledDispatcher, alarm/
// mutex-driven), the synchronized search-cache access in both
// repositories, the Ask durood/topic catch blocks, the
// bootstrap-retry scheduled-list refresh (MainViewModel,
// flow-driven), the history banner's strict-https gate (the
// shared isValidHttpUrlWithHost rule is asserted below), and
// the Order Now failure toast. Everything with a pure seam is
// asserted directly.
@RunWith(RobolectricTestRunner::class)
class AreaCRound17Test {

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

    private fun item(
        id: String = "a1",
        cloudPublished: Boolean = true,
        needsRepush: Boolean = false,
        end: Long = now + day
    ) = AnnouncementItem(
        id = id, title = "T", body = "B",
        startAtMillis = now - day, endAtMillis = end,
        updatedAtMillis = now - day,
        cloudPublished = cloudPublished,
        needsRepush = needsRepush
    )

    // P2-1: a merge write deletes cleared scheduledAt /
    // authorEmail / buttonUrl instead of resurrecting them.
    @Test
    fun mergeWriteDeletesClearedFields() {
        val cleared = AnnouncementItem(
            id = "a1", title = "T", body = "B",
            buttonText = "Join",
            buttonAction = AnnouncementAction.SHARE,
            buttonUrl = null,
            startAtMillis = now - day, endAtMillis = now + day,
            scheduledAtMillis = 0L,
            authorEmail = ""
        ).toFirestoreMap(nowMillis = now)
        assertTrue(cleared["authorEmail"] is FieldValue)
        assertTrue(cleared["scheduledAt"] is FieldValue)
        assertTrue(cleared["scheduledAtMillis"] is FieldValue)
        assertTrue(cleared["buttonUrl"] is FieldValue)
        @Suppress("UNCHECKED_CAST")
        val button = cleared["button"] as Map<String, Any?>
        assertTrue(button["url"] is FieldValue)

        // Present values still write through verbatim.
        val kept = AnnouncementItem(
            id = "a1", title = "T", body = "B",
            buttonText = "Join",
            buttonAction = AnnouncementAction.LINK,
            buttonUrl = "https://example.com/join",
            startAtMillis = now - day, endAtMillis = now + day,
            scheduledAtMillis = now + day,
            authorEmail = "owner@example.com"
        ).toFirestoreMap(nowMillis = now)
        assertEquals("owner@example.com", kept["authorEmail"])
        assertEquals(now + day, kept["scheduledAtMillis"])
        assertEquals("https://example.com/join", kept["buttonUrl"])
    }

    // P2-2: history merge keeps local pending work; a
    // tombstone still wins; ordinary local-only entries still
    // drop when the cloud list does not carry them.
    @Test
    fun historyMergeKeepsPendingWork() {
        val pending = AnnouncementHistoryEntry(
            announcement = item(id = "pending", cloudPublished = false),
            recordedAtMillis = now,
            status = AnnouncementHistoryStore.STATUS_SHOWN
        )
        val repush = AnnouncementHistoryEntry(
            announcement = item(id = "repush", needsRepush = true),
            recordedAtMillis = now,
            status = AnnouncementHistoryStore.STATUS_SHOWN
        )
        val ordinary = AnnouncementHistoryEntry(
            announcement = item(id = "ordinary"),
            recordedAtMillis = now,
            status = AnnouncementHistoryStore.STATUS_SHOWN
        )
        val merged = AnnouncementHistoryStore.mergeWithCloudAnnouncements(
            localEntries = listOf(pending, repush, ordinary),
            cloudAnnouncements = emptyList(),
            nowMillis = now
        )
        assertEquals(
            setOf("pending", "repush"),
            merged.map { it.announcement.id }.toSet()
        )

        // Offline (null cloud) merge: expired pending survives
        // the expiry prune.
        val expiredPending = AnnouncementHistoryEntry(
            announcement = item(
                id = "expired-pending",
                cloudPublished = false,
                end = now - day
            ),
            recordedAtMillis = now,
            status = AnnouncementHistoryStore.STATUS_SHOWN
        )
        val offline = AnnouncementHistoryStore.mergeWithCloudAnnouncements(
            localEntries = listOf(expiredPending),
            cloudAnnouncements = null,
            nowMillis = now
        )
        assertEquals(
            listOf("expired-pending"),
            offline.map { it.announcement.id }
        )

        // An explicit delete tombstone still removes pending.
        val tombstoned = AnnouncementHistoryStore.mergeWithCloudAnnouncements(
            localEntries = listOf(pending),
            cloudAnnouncements = emptyList(),
            tombstonedIds = setOf("pending"),
            nowMillis = now
        )
        assertTrue(tombstoned.isEmpty())
    }

    // P3: blank FCM alias never shadows a real retract id.
    @Test
    fun fcmRetractBlankAliasDoesNotShadow() {
        assertEquals(
            "real-id",
            fcmRetractAnnouncementId(
                mapOf("announcementId" to "", "id" to "real-id")
            )
        )
        assertEquals(
            "real-id",
            fcmRetractAnnouncementId(
                mapOf(
                    "announcementId" to "  ",
                    "id" to "",
                    "announcement_id" to "real-id"
                )
            )
        )
        assertEquals("", fcmRetractAnnouncementId(emptyMap()))
    }

    // P3: scoped fetch covers every end/deleted form the
    // parser accepts (numeric endAt, seconds-form
    // endAtMillis, string/map end, any truthy deleted).
    @Test
    fun scopedFetchCoversParserForms() {
        val repo = DuroodRepository(
            localDb = db,
            firestore = FirebaseFirestore.getInstance(),
            auth = FirebaseAuth.getInstance()
        )
        val specs = repo.announcementScopeQueries(now)
        fun has(
            field: String,
            lower: Any? = null,
            upper: Any? = null,
            equal: Any? = null,
            exclusive: Boolean = false
        ) = specs.any {
            it.field == field && it.lowerBound == lower &&
                it.upperBoundExclusive == upper &&
                it.equalTo == equal && it.lowerExclusive == exclusive
        }
        assertTrue(has("endAtMillis", lower = now))
        assertTrue(
            has(
                "endAtMillis",
                lower = now / 1000L,
                upper = 10_000_000_000L
            )
        )
        // Numeric endAt / end_at, fenced below a Timestamp.
        assertTrue(
            specs.any {
                it.field == "endAt" && it.lowerBound == now / 1000L &&
                    it.upperBoundExclusive is com.google.firebase.Timestamp
            }
        )
        assertTrue(
            specs.any {
                it.field == "end_at" && it.lowerBound == now / 1000L &&
                    it.upperBoundExclusive is com.google.firebase.Timestamp
            }
        )
        // String/map end forms.
        assertTrue(has("endAt", lower = ""))
        assertTrue(has("end_at", lower = ""))
        // Any truthy deleted form.
        assertTrue(has("deleted", equal = true))
        assertTrue(has("deleted", lower = true, exclusive = true))
    }

    // P3: edit preserves a pre-policy http link/image
    // verbatim (non-openable under strict https), while a
    // fresh create still drops invalid URLs; the history
    // banner rule rejects http/userinfo.
    @Test
    fun editPreservesHttpLinkAndImage() {
        val edited = buildAnnouncementItemFromForm(
            title = "Fixed", body = "Body", isLinkType = true,
            linkUrl = "http://example.com/join",
            buttonText = "Join",
            imageUrl = "http://example.com/banner.png",
            targetAudience = AnnouncementAudience.ALL,
            inactiveDaysThreshold = 3,
            scheduledAtMillis = 0L, nowMillis = now,
            existingId = "ann_1",
            existingStartAtMillis = now - day,
            existingEndAtMillis = now + day,
            existingButtonAction = AnnouncementAction.LINK
        )
        assertEquals(AnnouncementAction.LINK, edited.buttonAction)
        assertEquals("http://example.com/join", edited.buttonUrl)
        assertEquals("http://example.com/banner.png", edited.imageUrl)
        // Preserved but never openable / loadable.
        assertFalse(isValidHttpUrlWithHost(edited.buttonUrl!!))
        assertFalse(isValidHttpUrlWithHost(edited.imageUrl!!))
        assertFalse(
            isValidHttpUrlWithHost("https://trusted.example@evil.example/x")
        )
        assertTrue(isValidHttpUrlWithHost("https://example.com/x"))

        val fresh = buildAnnouncementItemFromForm(
            title = "New", body = "Body", isLinkType = true,
            linkUrl = "http://example.com/join",
            buttonText = "Join",
            imageUrl = "http://example.com/banner.png",
            targetAudience = AnnouncementAudience.ALL,
            inactiveDaysThreshold = 3,
            scheduledAtMillis = 0L, nowMillis = now
        )
        assertEquals(AnnouncementAction.NONE, fresh.buttonAction)
        assertEquals(null, fresh.buttonUrl)
        assertEquals(null, fresh.imageUrl)
    }

    // P3: stored keywords fold Urdu digits; keywordsNorm
    // derives from keywords/title when absent (import and
    // scorer), so the entry is findable.
    @Test
    fun storedKeywordsFoldDigitsAndNormDerives() {
        assertEquals(
            listOf("5", "55"),
            normalizeKeywords(listOf("۵", "۵۵", "5"))
        )
        assertEquals(
            listOf("drd", "shrf"),
            deriveKeywordsNorm(listOf("durood sharif"))
        )
        assertEquals(
            listOf("drd", "fzlt"),
            deriveKeywordsNorm(emptyList(), listOf("Durood fazilat"))
        )

        // Import: no keywordsNorm in the file -> derived text.
        val rows = LocalDataSync.parseQaArray(
            JSONArray(
                """[{"id":"q1","question":"Durood ki fazilat",""" +
                    """"answer":"A","title":"Durood fazilat",""" +
                    """"keywords":["durood","fazilat"]}]"""
            )
        )
        assertEquals(1, rows.size)
        assertTrue(rows[0].keywordsNormText.contains(" drd "))
        assertTrue(rows[0].keywordsNormText.contains(" fzlt "))

        // Scorer: no keywordsNorm and no keywords -> title.
        val repo = QaRepository(context, db)
        val scored = repo.scoreQaEntries(
            listOf(
                QaEntry(
                    id = "q1",
                    question = "Durood ki fazilat kya hai",
                    answer = "A",
                    title = "Durood fazilat"
                )
            ),
            repo.tokenize("durood fazilat")
        )
        assertEquals(listOf("q1"), scored.map { it.first.id })
    }

    // P3: book fetch drops bare-digit noise; prefix matching
    // is exact-only for single chars and digits.
    @Test
    fun bookFetchDigitNoiseAndPrefixTightened() {
        val repo = BookRepository(context, db)
        assertEquals(
            listOf("bahar", "shariat"),
            repo.fetchTokensFor(
                BookRepository.SmartFilters(),
                listOf("bahar", "shariat", "2")
            )
        )
        // A lone digit / calendar year stays fetchable.
        assertEquals(
            listOf("2"),
            repo.fetchTokensFor(BookRepository.SmartFilters(), listOf("2"))
        )
        assertEquals(
            listOf("bahar", "2024"),
            repo.fetchTokensFor(
                BookRepository.SmartFilters(),
                listOf("bahar", "2024")
            )
        )
        assertEquals(
            listOf("bahar"),
            repo.fallbackTokens(listOf("bahar", "2"))
        )

        assertFalse(repo.bookKeywordMatches("2023", "2"))
        assertFalse(repo.bookKeywordMatches("aaliya", "a"))
        assertFalse(repo.bookKeywordMatches("2023", "202"))
        assertTrue(repo.bookKeywordMatches("2", "2"))
        assertTrue(repo.bookKeywordMatches("hidayah", "hid"))
        assertTrue(repo.bookKeywordMatches("hid", "hidayah"))

        // Scorer: keyword "2023" gives no credit for token "2".
        val noise = repo.scoreEntries(
            listOf(
                BookEntry(
                    id = "b1", title = "Paper",
                    driveUrl = "https://example.com",
                    keywords = listOf("2023")
                )
            ),
            listOf("2"),
            requested = null
        )
        assertTrue(noise.isEmpty())
    }

    // P3: malformed aiEnabled fails closed; absent keeps the
    // legacy default.
    @Test
    fun aiEnabledMalformedFailsClosed() {
        assertTrue(parseAiEnabled(emptyMap()))
        assertTrue(parseAiEnabled(mapOf("aiEnabled" to null)))
        assertTrue(parseAiEnabled(mapOf("aiEnabled" to true)))
        assertFalse(parseAiEnabled(mapOf("aiEnabled" to false)))
        assertFalse(parseAiEnabled(mapOf("aiEnabled" to "false")))
        assertFalse(parseAiEnabled(mapOf("aiEnabled" to 0)))
        assertFalse(parseAiEnabled(mapOf("aiEnabled" to listOf(true))))
    }

    // P3: the AK Qurbat prefilled salam carries airaab.
    @Test
    fun akQurbatSalamHasAiraab() {
        val text = URLDecoder.decode(
            AK_QURBAT_ORDER_URL.substringAfter("text="),
            "UTF-8"
        )
        assertEquals(
            "اَلسَّلَامُ عَلَيْكُمْ وَرَحْمَةُ اللّٰهِ وَبَرَكَاتُهُ",
            text
        )
    }
}
