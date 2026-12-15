package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementParser
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.data.local.deriveKeywordsNorm
import com.example.data.local.mergeKeywordsNorm
import com.example.data.local.normalizeSearchToken
import com.example.data.local.stripArabicDiacritics
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.LocalDataSync
import com.example.qa.QaEntry
import com.example.qa.QaRepository
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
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

// Round 19 Area C regression tests.
// Structural (not directly testable here): the retry /
// direct-publish tombstone handling and the transactional
// marker clear (DuroodRepository, network-driven — their
// pure decisions are asserted below), and the dispatch
// pre-post gate re-resolving the audience after the banner
// download (AnnouncementScheduledDispatcher / helper,
// download-driven). Everything with a pure seam is
// asserted directly.
@RunWith(RobolectricTestRunner::class)
class AreaCRound19Test {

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

    private fun repo() = DuroodRepository(
        localDb = db,
        firestore = FirebaseFirestore.getInstance(),
        auth = FirebaseAuth.getInstance()
    )

    // P2-1: a retry first-publish over a tombstone is
    // DELETED (never written, never marked published, never
    // resurrected); a live doc is WRITE_EXISTING, no doc is
    // WRITE_NEW. The merge map itself never touches the
    // tombstone fields.
    @Test
    fun retryFirstPublishOverTombstoneIsDeleted() {
        val repo = repo()
        listOf<Any?>(true, 1, "yes").forEach { flag ->
            assertEquals(
                DuroodRepository.RetryFirstPublishGate.DELETED,
                repo.retryFirstPublishGate(
                    exists = true,
                    data = mapOf(
                        "title" to "T", "deleted" to flag,
                        "deletedAtMillis" to now
                    )
                )
            )
        }
        assertEquals(
            DuroodRepository.RetryFirstPublishGate.WRITE_EXISTING,
            repo.retryFirstPublishGate(
                exists = true,
                data = mapOf("title" to "T", "deleted" to false)
            )
        )
        assertEquals(
            DuroodRepository.RetryFirstPublishGate.WRITE_NEW,
            repo.retryFirstPublishGate(exists = false, data = null)
        )
        val map = AnnouncementItem(
            id = "a1", title = "T", body = "B",
            startAtMillis = now, endAtMillis = now + day
        ).toFirestoreMap(now)
        assertFalse(map.containsKey("deleted"))
        assertFalse(map.containsKey("deletedAtMillis"))
    }

    // P3-8 (marker): the clear decision — malformed / zero
    // versions never clear, a current-version marker never
    // clears, an older marker clears, a legacy versionless
    // marker clears, a tombstone is DELETED.
    @Test
    fun pushMarkerClearDecisionIsVersionConditional() {
        val repo = repo()
        val clear = DuroodRepository.PushMarkerClearResult.CLEARED
        val noMarker = DuroodRepository.PushMarkerClearResult.NO_MARKER
        val deleted = DuroodRepository.PushMarkerClearResult.DELETED

        assertEquals(noMarker, repo.pushMarkerClearDecision(null))
        assertEquals(
            noMarker,
            repo.pushMarkerClearDecision(mapOf("title" to "T"))
        )
        assertEquals(
            deleted,
            repo.pushMarkerClearDecision(
                mapOf(
                    "deleted" to true,
                    "pushSentAtMillis" to now
                )
            )
        )
        // Legacy marker, no version field at all.
        assertEquals(
            clear,
            repo.pushMarkerClearDecision(
                mapOf("pushSentAtMillis" to now)
            )
        )
        // Malformed / zero marker version: never clear.
        listOf<Any?>("abc", 0L, -5L).forEach { version ->
            assertEquals(
                noMarker,
                repo.pushMarkerClearDecision(
                    mapOf(
                        "pushSentAtMillis" to now,
                        "pushSentVersion" to version,
                        "updatedAtMillis" to now
                    )
                )
            )
        }
        // Doc with no readable version: never clear.
        assertEquals(
            noMarker,
            repo.pushMarkerClearDecision(
                mapOf(
                    "pushSentAtMillis" to now,
                    "pushSentVersion" to now
                )
            )
        )
        // Current version already pushed: leave it.
        assertEquals(
            noMarker,
            repo.pushMarkerClearDecision(
                mapOf(
                    "pushSentAtMillis" to now,
                    "pushSentVersion" to now,
                    "updatedAtMillis" to now
                )
            )
        )
        // Older marker: clear so the edit re-pushes once.
        assertEquals(
            clear,
            repo.pushMarkerClearDecision(
                mapOf(
                    "pushSentAtMillis" to now - day,
                    "pushSentVersion" to now - day,
                    "updatedAtMillis" to now
                )
            )
        )
    }

    // P3-2: generic tokens (durood / fazilat) never flood
    // the Durood entries; one distinctive fazilat keyword
    // still returns its entry; title words alone do not
    // pass the ordinary keyword floor.
    @Test
    fun genericTokensDoNotFloodDurood() {
        val repo = QaRepository(context, db)
        fun durood(id: String, name: String, norm: List<String>) =
            QaEntry(
                id = id, question = name, answer = "A",
                title = name,
                category = LocalDataSync.DUROOD_CATEGORY,
                keywordsNorm = norm
            )
        val entries = listOf(
            durood(
                "d1", "Durood-e-Taj",
                listOf("drd", "fzlt", "khwb", "tj")
            ),
            durood(
                "d2", "Durood-e-Shifa",
                listOf("drd", "fzlt", "shf")
            ),
            durood(
                "d3", "Istighfar",
                listOf("drd", "fzlt", "rzq")
            )
        )
        assertTrue(
            repo.scoreQaEntries(
                entries, repo.tokenize("durood")
            ).isEmpty()
        )
        assertTrue(
            repo.scoreQaEntries(
                entries, repo.tokenize("fazilat")
            ).isEmpty()
        )
        assertTrue(
            repo.scoreQaEntries(
                entries, repo.tokenize("درود")
            ).isEmpty()
        )
        assertEquals(
            listOf("d1"),
            repo.scoreQaEntries(
                entries, repo.tokenize("khwab")
            ).map { it.first.id }
        )
        assertEquals(
            listOf("d1"),
            repo.scoreQaEntries(
                entries, repo.tokenize("durood khwab")
            ).map { it.first.id }
        )

        // Ordinary Q&A: a shared title word is not a
        // keyword signal ("wazu tareeqa" must not return
        // the namaz entry); the exact title still matches.
        val qa = QaEntry(
            id = "q1", question = "Namaz ka tareeqa",
            answer = "A", title = "Namaz ka tareeqa",
            category = "Madani Muzakra",
            keywordsNorm = listOf("nmz", "trq")
        )
        assertTrue(
            repo.scoreQaEntries(
                listOf(qa), repo.tokenize("wazu tareeqa")
            ).isEmpty()
        )
        assertEquals(
            listOf("q1"),
            repo.scoreQaEntries(
                listOf(qa), repo.tokenize("namaz tareeqa")
            ).map { it.first.id }
        )

        // The general question whose title IS the generic
        // phrase still answers "durood fazilat".
        val general = QaEntry(
            id = "q2", question = "Durood Pak ki fazilat",
            answer = "A", title = "Durood Pak ki fazilat",
            category = "Madani Muzakra",
            keywordsNorm = listOf("drd", "pk", "fzlt")
        )
        assertEquals(
            listOf("q2"),
            repo.scoreQaEntries(
                listOf(general) + entries,
                repo.tokenize("durood fazilat")
            ).map { it.first.id }
        )
    }

    // P3-3: the deterministic no-id seed distinguishes on
    // every data field, dedups a same-day redelivery, and
    // lets an identical resend on a later day through.
    @Test
    fun fcmNoIdSeedDistinguishesAndBucketsBySentDay() {
        val base = mapOf("title" to "T", "body" to "B")
        fun idOf(
            data: Map<String, String>,
            sentTime: Long = 0L
        ) = AnnouncementParser.parseFromFcmData(
            messageId = null, notificationTitle = null,
            notificationBody = null, data = data,
            sentTimeMillis = sentTime
        )!!.id

        val baseId = idOf(base)
        listOf(
            "buttonAction" to "OPEN_LINK",
            "button_action" to "OPEN_LINK",
            "targetAudience" to "INCOMPLETE_DAILY_TARGET",
            "audience" to "INCOMPLETE_DAILY_TARGET",
            "showOnce" to "true",
            "isUrgent" to "true",
            "urgent" to "true",
            "maxShowsPerDay" to "1",
            "maxShowsPerWeek" to "2",
            "priority" to "5",
            "active" to "false",
            "inactiveDays" to "7",
            "updatedAtMillis" to now.toString()
        ).forEach { (key, value) ->
            assertNotEquals(key, baseId, idOf(base + (key to value)))
        }

        // Redelivery: same sent time, same id. Same day:
        // still the same id. Next week: a new announcement.
        val sent = now - (now % day) + 3_600_000L
        assertEquals(idOf(base, sent), idOf(base, sent))
        assertEquals(
            idOf(base, sent),
            idOf(base, sent + 3_600_000L)
        )
        assertNotEquals(
            idOf(base, sent),
            idOf(base, sent + 7 * day)
        )
    }

    // P3-4: airaab folds on both sides — درود finds دُرُود
    // and a vocalised query tokenizes whole.
    @Test
    fun arabicAiraabFoldsInSearch() {
        assertEquals("درود", stripArabicDiacritics("دُرُود"))
        assertEquals("درود", normalizeSearchToken("دُرُود"))
        // Round 24 Area C (P2): ة folds to ہ with the other
        // Arabic/Urdu variants in the shared normalization.
        assertEquals(
            "صلوہ", stripArabicDiacritics("صَلٰوة")
        )

        val qa = QaRepository(context, db)
        assertEquals(listOf("درود"), qa.tokenize("دُرُود"))
        assertEquals(
            qa.tokenize("درود"), qa.tokenize("دُرُود")
        )
        assertTrue(
            "درود" in qa.storedScorerWords("دُرُودِ تَاج")
        )
        // Stored side: a vocalised keyword lands bare in
        // the merged keywordsNorm (fetch text + scorer).
        assertTrue(
            "درود" in mergeKeywordsNorm(
                listOf("دُرُود"), emptyList()
            )
        )
        // A vocalised fazilat query still scores its entry.
        val entry = QaEntry(
            id = "d1", question = "Durood-e-Taj", answer = "A",
            title = "Durood-e-Taj",
            category = LocalDataSync.DUROOD_CATEGORY,
            keywordsNorm = listOf("خواب")
        )
        assertEquals(
            listOf("d1"),
            qa.scoreQaEntries(
                listOf(entry), qa.tokenize("خَوَاب")
            ).map { it.first.id }
        )

        val books = BookRepository(context, db)
        assertTrue("درود" in books.tokenize("دُرُود شریف"))
    }

    // P3-5: the glued-Urdu year rule is one rule for the
    // parser, the tokenizer and the stored matcher.
    @Test
    fun gluedUrduYearTokenRule() {
        val repo = BookRepository(context, db)
        assertTrue(repo.containsCalendarYear("پیپر2023", 2023))
        assertTrue(repo.containsCalendarYear("2023پیپر", 2023))
        assertTrue(repo.containsCalendarYear("پیپر-2023", 2023))
        assertFalse(repo.containsCalendarYear("paper2023", 2023))
        assertFalse(repo.containsCalendarYear("paper2023x", 2023))
        assertFalse(repo.containsCalendarYear("Paper 12023", 2023))
        assertFalse(repo.containsCalendarYear("Paper 20230", 2023))

        assertEquals(2023, repo.parseCalendarYear("پیپر2023"))
        assertEquals(2023, repo.parseCalendarYear("پیپر 2023"))
        assertNull(repo.parseCalendarYear("paper2023"))
        assertNull(repo.parseCalendarYear("12023"))

        assertEquals(
            listOf("پیپر", "2023"), repo.tokenize("پیپر2023")
        )
        val filters = repo.parseSmartFilters(
            "پیپر2023", requested = "past_paper"
        )
        assertEquals(2023, filters.calendarYear)
        assertTrue(filters.bookTokens.isEmpty())
        assertTrue(
            repo.matchesFilters(
                BookEntry(
                    id = "b1", title = "قطبی پیپر2023",
                    type = "past_paper",
                    keywords = listOf("پیپر2023")
                ),
                BookRepository.SmartFilters(
                    calendarYear = 2023
                )
            )
        )
    }

    // P3-6: the cap is shared fairly — a long stored list
    // cannot cut the derivation, and long keywords cannot
    // cut the title/fazilat fallback.
    @Test
    fun keywordsNormCapIsSharedFairly() {
        val stored = (0 until 300).map { "stored$it" }
        val merged = mergeKeywordsNorm(
            stored, emptyList(), listOf("khwab shifa rizq")
        )
        assertEquals(192, merged.size)
        assertTrue("khwb" in merged)
        assertTrue("shf" in merged)
        assertTrue("rzq" in merged)

        val keywords = (0 until 300).map { "keyword$it" }
        val derived = deriveKeywordsNorm(
            keywords, listOf("khwab shifa")
        )
        assertEquals(192, derived.size)
        assertTrue("khwb" in derived)
        assertTrue("shf" in derived)
    }

    // P3-7: tombstone / malformed scopes are capped; the
    // live scopes stay unbounded so no live doc is missed.
    @Test
    fun scopedFetchBoundsNeverExpiringQueries() {
        val repo = repo()
        val specs = repo.announcementScopeQueries(now)
        val cap = repo.ANNOUNCEMENT_SCOPE_QUERY_LIMIT
        // Tombstones capped.
        assertTrue(
            specs.filter { it.field == "deleted" }
                .all { it.limit == cap }
        )
        assertEquals(
            2, specs.count { it.field == "deleted" }
        )
        // Malformed / string-map ends capped.
        assertTrue(
            specs.filter { it.upperBoundInclusive == 0L }
                .all { it.limit == cap }
        )
        assertTrue(
            specs.filter { it.lowerBound == "" }
                .all { it.limit == cap }
        )
        // Live scopes unbounded.
        assertTrue(
            specs.any {
                it.field == "endAtMillis" &&
                    it.lowerBound == now && it.limit == null
            }
        )
        assertTrue(
            specs.filter {
                it.lowerBound is com.google.firebase.Timestamp
            }.all { it.limit == null }
        )
    }

    // P3-8: a newer bundled starter imports over a ready
    // phone; same/older never overwrites ready data; a
    // not-ready phone always imports.
    @Test
    fun bundledStarterImportsWhenNewer() {
        assertTrue(
            LocalDataSync.shouldImportBundledStarter(
                localVersion = 12, starterReady = true,
                bundledVersion = 13
            )
        )
        assertFalse(
            LocalDataSync.shouldImportBundledStarter(
                localVersion = 13, starterReady = true,
                bundledVersion = 13
            )
        )
        assertFalse(
            LocalDataSync.shouldImportBundledStarter(
                localVersion = 13, starterReady = true,
                bundledVersion = 12
            )
        )
        assertTrue(
            LocalDataSync.shouldImportBundledStarter(
                localVersion = 13, starterReady = false,
                bundledVersion = 12
            )
        )
        assertTrue(
            LocalDataSync.shouldImportBundledStarter(
                localVersion = null, starterReady = false,
                bundledVersion = 12
            )
        )
    }
}
