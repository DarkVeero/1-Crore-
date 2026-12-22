package com.example

import android.content.Context
import androidx.compose.ui.text.LinkAnnotation
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementAction
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementParser
import com.example.announcements.AnnouncementScheduleStore
import com.example.announcements.OrderedIdListStore
import com.example.announcements.firstRecognisedButtonAction
import com.example.announcements.httpsUrlForOpening
import com.example.announcements.isValidHttpUrlWithHost
import com.example.announcements.isValidVersionedAnnouncementEntry
import com.example.data.local.AppDatabase
import com.example.data.local.LocalBookEntity
import com.example.data.local.LocalDataMetaEntity
import com.example.data.local.boundedBookVolumeNumber
import com.example.data.local.normalizeBookVolume
import com.example.data.local.ordinalBookVolumeNumber
import com.example.data.local.ordinalPairBookVolumeNumbers
import com.example.data.local.unsafeCombinedBookVolumeKey
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.ui.components.buildLinkifiedAnnouncementBody
import com.example.ui.components.isAllowedAskLink
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 41 Area C regression tests (written, not run
// here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound41Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val now = System.currentTimeMillis()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(
            context, AppDatabase::class.java
        ).allowMainThreadQueries().build()
        listOf(
            "one_crore_scheduled_announcements_prefs",
            "one_crore_announcements_prefs",
            "one_crore_announcement_history_prefs",
            "ask_history_prefs"
        ).forEach { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE)
                .edit().clear().commit()
        }
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun schedulePrefs() = context.getSharedPreferences(
        "one_crore_scheduled_announcements_prefs",
        Context.MODE_PRIVATE
    )

    private fun historyPrefs() = context.getSharedPreferences(
        "one_crore_announcement_history_prefs",
        Context.MODE_PRIVATE
    )

    // NEW1: a full-cap darja equality list still
    // unions when an audience filter is present —
    // the DAO has no audience scope, so the 30
    // newest (all girls) starved a boys query.
    @Test
    fun audienceFilterUnionsAtFullDarjaCap() = runBlocking {
        val books = BookRepository(context, db)
        db.localDataMetaDao().upsert(
            LocalDataMetaEntity("books", 1, now, 50)
        )
        val girls = (1..35).map { i ->
            LocalBookEntity.fromBookEntry(
                BookEntry(
                    id = "girl_$i",
                    title = "Aalmiya Girls Book $i",
                    driveUrl = "https://drive.google.com" +
                        "/file/d/g$i",
                    darja = "عالمیہ دوم",
                    audience = "girls",
                    keywords = listOf(
                        "عالمیہ", "aalmiya", "girls"
                    )
                ),
                createdAtMillis = now - i
            )
        }
        val boys = (1..15).map { i ->
            LocalBookEntity.fromBookEntry(
                BookEntry(
                    id = "boy_$i",
                    title = "Aalmiya Boys Book $i",
                    driveUrl = "https://drive.google.com" +
                        "/file/d/b$i",
                    darja = "عالمیہ دوم",
                    audience = "boys",
                    keywords = listOf(
                        "عالمیہ", "aalmiya", "boys"
                    )
                ),
                createdAtMillis = now - 100_000L - i
            )
        }
        db.localBookDao().insertAll(girls + boys)
        val outcome = books.searchKeyword(
            "عالمیہ دوم boys", isOnline = false
        )
        assertEquals(15, outcome.entries.size)
        assertTrue(
            outcome.entries.all { it.id.startsWith("boy_") }
        )
        // The girls side still fills its list.
        val girlsOutcome = books.searchKeyword(
            "عالمیہ دوم girls", isOnline = false
        )
        assertTrue(girlsOutcome.entries.isNotEmpty())
        assertTrue(
            girlsOutcome.entries.all {
                it.id.startsWith("girl_")
            }
        )
    }

    // NEW2: number word + plural volume noun is a
    // reversed set count, like the digit twin; the
    // word leaves the fetch tokens.
    @Test
    fun numberWordPluralVolumeCountFormsSet() {
        val books = BookRepository(context, db)
        for (query in listOf(
            "bahar teen jilden", "bahar teen jildain",
            "bahar teen hissay", "bahar teen hisse",
            "bahar three parts", "bahar three volumes"
        )) {
            assertTrue(query, books.isSetRequest(query))
            assertEquals(
                query, 3, books.firstVolumesCount(query)
            )
            assertEquals(
                query, 3, books.reversedSetCount(query)
            )
            assertEquals(
                query,
                listOf("bahar"),
                books.tokenize(query)
            )
        }
        for (query in listOf("بہار تین جلدیں", "بہار تین حصے")) {
            assertTrue(query, books.isSetRequest(query))
            assertEquals(
                query, 3, books.firstVolumesCount(query)
            )
            assertEquals(
                query,
                listOf("بہار"),
                books.tokenize(query)
            )
        }
        assertEquals(
            "تین",
            books.reversedSetCountWord("بہار تین جلدیں")
        )
        // Guards: no volume noun, no set; a bare
        // plural noun carries no count.
        assertFalse(books.isSetRequest("bahar teen kitab"))
        assertTrue("teen" in books.tokenize("bahar teen"))
        assertNull(books.reversedSetCount("bahar jilden"))
        assertFalse(books.isSetRequest("bahar jilden"))
    }

    // NEW3: "kul" is a set fetch want-word like
    // every other STOPWORDS quantifier.
    @Test
    fun kulWantWordKeepsFetchTokens() {
        val books = BookRepository(context, db)
        assertEquals(
            listOf("kul", "jilden"),
            books.tokenize("kul 5 jilden")
        )
        assertEquals(
            listOf("kul", "jilden"),
            books.tokenize("kul jilden")
        )
        for (quantifier in listOf(
            "tamam", "saari", "sari", "kul", "poori",
            "puri", "sab", "sabhi", "mukammal", "complete"
        )) {
            assertTrue(
                quantifier,
                quantifier in books.tokenize(
                    "$quantifier 5 jilden"
                )
            )
        }
        // Beside a book name the want-words still drop.
        assertEquals(
            listOf("bahar"),
            books.tokenize("bahar kul jilden")
        )
    }

    // NEW4: ordinal pair without و is combined;
    // "doam" is volume 2.
    @Test
    fun ordinalPairWithoutWawAndDoam() {
        val books = BookRepository(context, db)
        val shipped = BookEntry(
            title = "تعلیمات قرآن حصہ اول دوم"
        )
        assertEquals(
            setOf(1, 2),
            ordinalPairBookVolumeNumbers(shipped.title)
        )
        assertEquals(setOf(1, 2), books.volumeNumbers(shipped))
        assertNull(books.volumeNumber(shipped))
        assertEquals(
            listOf(shipped),
            books.filterToVolume(listOf(shipped), 2)
        )
        assertNull(books.requestedVolume("تعلیمات حصہ اول دوم"))
        assertNull(books.firstVolumesCount("حصہ اول دوم"))
        // Field form keeps its text, never volume 1.
        assertNull(boundedBookVolumeNumber("حصہ اول دوم"))
        assertEquals(
            "حصہ اول دوم", normalizeBookVolume("حصہ اول دوم")
        )
        // Dedup meets the و pair and the digit twin.
        assertEquals(
            books.bookDedupKey(
                BookEntry(title = "کتاب حصہ اول و دوم")
            ),
            books.bookDedupKey(
                BookEntry(title = "کتاب حصہ اول دوم")
            )
        )
        assertEquals(
            books.bookDedupKey(
                BookEntry(title = "کتاب جلد 1/2")
            ),
            books.bookDedupKey(
                BookEntry(title = "کتاب حصہ اول دوم")
            )
        )
        // doam = 2, query and stored sides.
        assertEquals(2, books.requestedVolume("bahar jild doam"))
        assertEquals(2, ordinalBookVolumeNumber("jild doam"))
        assertEquals(2, boundedBookVolumeNumber("doam"))
        assertEquals(
            setOf(2),
            books.volumeNumbers(
                BookEntry(title = "Bahar Shariat jild doam")
            )
        )
        assertEquals(
            setOf(1, 2),
            ordinalPairBookVolumeNumbers("hissa awwal doam")
        )
        // Guards: no volume word, no pair; all-equal
        // is the single volume.
        assertTrue(
            ordinalPairBookVolumeNumbers("عامہ اول دوم")
                .isEmpty()
        )
        assertTrue(
            ordinalPairBookVolumeNumbers("اول دوم").isEmpty()
        )
        assertEquals(
            setOf(1),
            books.volumeNumbers(
                BookEntry(title = "کتاب حصہ اول اول")
            )
        )
    }

    // NEW5: bidi controls stop the linkify match
    // and both https validators reject them.
    @Test
    fun bidiControlsStopLinkifyAndFailValidators() {
        val controls = listOf(
            '\u180E', '\u202A', '\u202B', '\u202C',
            '\u202D', '\u202E', '\u2066', '\u2067',
            '\u2068', '\u2069', '\uFFF9', '\uFFFA',
            '\uFFFB'
        )
        for (control in controls) {
            val url = "https://example.com/a${control}evil"
            assertFalse(
                "U+%04X".format(control.code),
                isValidHttpUrlWithHost(url)
            )
            assertFalse(
                "U+%04X".format(control.code),
                isAllowedAskLink(url)
            )
            assertNull(httpsUrlForOpening(url))
        }
        // Linkify stops before the control: the
        // tappable part is the clean prefix, the
        // body text itself is untouched.
        val body = "dekho https://example.com/a\u202Eevil end"
        val linkified = buildLinkifiedAnnouncementBody(body)
        val annotations = linkified.getLinkAnnotations(
            0, linkified.length
        )
        assertEquals(1, annotations.size)
        assertEquals(
            "https://example.com/a",
            (annotations.first().item as LinkAnnotation.Url).url
        )
        assertEquals(body, linkified.text)
        // Guards: plain and IRI links still pass.
        assertTrue(
            isValidHttpUrlWithHost("https://example.com/a")
        )
        assertTrue(
            isAllowedAskLink(
                "https://ur.wikipedia.org/wiki/پاکستان"
            )
        )
    }

    // NEW6: corrupt tombstone/dispatched entries
    // filter before the cap, quarantine aside, and
    // never evict a real entry.
    @Test
    fun corruptVersionedEntriesFreeCapSlots() {
        // Entry judgement.
        assertTrue(isValidVersionedAnnouncementEntry("plain_1"))
        assertTrue(isValidVersionedAnnouncementEntry("id_1:0"))
        assertTrue(
            isValidVersionedAnnouncementEntry("id_1:$now")
        )
        assertTrue(
            isValidVersionedAnnouncementEntry("a\\:123")
        )
        assertTrue(
            isValidVersionedAnnouncementEntry("a\\:123:456")
        )
        for (bad in listOf(
            "a/b:123", "a/b", ".:123", "__x__:1",
            "id_1:99999999999999",
            "id_1:99999999999999999999",
            "", " id_1:1"
        )) {
            assertFalse(bad, isValidVersionedAnnouncementEntry(bad))
        }

        // Tombstones: 200 real + corrupt newest read
        // as all 200 real, raw quarantined, and the
        // next write persists only valid entries.
        val tombstones = JSONArray()
        for (i in 0 until 200) tombstones.put("real_$i:$now")
        tombstones.put("a/b:99999999999999")
        tombstones.put("real_x:99999999999999")
        historyPrefs().edit()
            .putString(
                "history_tombstones_u1", tombstones.toString()
            ).commit()
        val read = AnnouncementHistoryStore
            .getTombstonedIds(context, "u1")
        assertEquals(200, read.size)
        assertTrue("real_0:$now" in read)
        // Cluster B reclassify (proof): Android
        // org.json JSONStringer escapes '/' as
        // "\/", so the quarantined raw carries
        // a\/b, never a/b — the quarantine
        // itself worked; the assert form was
        // wrong for the Android serializer.
        assertTrue(
            historyPrefs().readPreservedCorruptRaw(
                "history_tombstones_u1"
            )?.contains("a\\/b") == true
        )
        OrderedIdListStore.addBounded(
            historyPrefs(), "history_tombstones_u1",
            "new_1", 200,
            versionedAnnouncementIds = true
        )
        val storedRaw = historyPrefs().getString(
            "history_tombstones_u1", ""
        ).orEmpty()
        assertFalse("a\\/b" in storedRaw)
        assertFalse("99999999999999" in storedRaw)
        assertEquals(
            200,
            AnnouncementHistoryStore
                .getTombstonedIds(context, "u1").size
        )

        // Dispatched guard: corrupt huge-version
        // entries hold no slot in the prune and
        // leave on the next mark's write.
        val entries = (1..200).map { "id$it:$it" }.toSet() +
            setOf(
                "a/b:99999999999999",
                "huge_1:99999999999999"
            )
        val kept = AnnouncementScheduleStore
            .pruneDispatchedEntries(entries, emptySet())
        assertEquals(200, kept.size)
        assertTrue("id1:1" in kept)
        assertFalse(kept.any { "99999999999999" in it })

        schedulePrefs().edit().putStringSet(
            "dispatched_push_announcement_ids",
            (0 until 200).map { "guard_$it:${now - it}" }
                .toSet() + "a/b:99999999999999"
        ).commit()
        assertEquals(
            200,
            AnnouncementScheduleStore
                .allDispatchedAnnouncementIds(context).size
        )
        assertTrue(
            schedulePrefs().readPreservedCorruptRaw(
                "dispatched_push_announcement_ids"
            )?.contains("a/b") == true
        )
        AnnouncementScheduleStore.markPushDispatched(
            context, "new_guard", now
        )
        val storedSet = schedulePrefs().getStringSet(
            "dispatched_push_announcement_ids", emptySet()
        ).orEmpty()
        assertFalse(storedSet.any { "a/b" in it })
        assertTrue(storedSet.size <= 200)
        assertTrue(
            AnnouncementScheduleStore.wasPushDispatched(
                context, "new_guard", now
            )
        )
    }

    // NEW7: first recognised button-action alias
    // wins; explicit "none" is recognised.
    @Test
    fun bogusButtonActionDoesNotShadowLink() {
        assertEquals(
            "link",
            firstRecognisedButtonAction("bogus", "link")
        )
        assertEquals(
            "none",
            firstRecognisedButtonAction("none", "link")
        )
        assertEquals(
            "link",
            firstRecognisedButtonAction(" LINK ")
        )
        assertNull(firstRecognisedButtonAction("bogus", ""))
        assertNull(firstRecognisedButtonAction(null, 42))

        val bogusOverLink = AnnouncementParser
            .parseAnnouncementDocument(
                "ann_1",
                mapOf(
                    "title" to "Notice",
                    "body" to "Body",
                    "button" to mapOf(
                        "text" to "Join",
                        "action" to "bogus"
                    ),
                    "buttonAction" to "link",
                    "buttonUrl" to "https://example.com/join"
                )
            )
        assertEquals(
            AnnouncementAction.LINK, bogusOverLink?.buttonAction
        )
        assertEquals("Join", bogusOverLink?.buttonText)
        assertEquals(true, bogusOverLink?.hasActionButton)

        // Explicit none wins over a stale link alias.
        val explicitNone = AnnouncementParser
            .parseAnnouncementDocument(
                "ann_2",
                mapOf(
                    "title" to "Notice",
                    "body" to "Body",
                    "button" to mapOf(
                        "text" to "Join",
                        "action" to "none"
                    ),
                    "buttonAction" to "link",
                    "buttonUrl" to "https://example.com/join"
                )
            )
        assertEquals(
            AnnouncementAction.NONE, explicitNone?.buttonAction
        )
        assertNull(explicitNone?.buttonText)
        assertEquals(false, explicitNone?.hasActionButton)

        // No recognised alias reads absent: the url
        // inference stands, as for a blank action.
        val bogusOnly = AnnouncementParser
            .parseAnnouncementDocument(
                "ann_3",
                mapOf(
                    "title" to "Notice",
                    "body" to "Body",
                    "buttonAction" to "bogus",
                    "buttonUrl" to "https://example.com/join"
                )
            )
        assertEquals(
            AnnouncementAction.LINK, bogusOnly?.buttonAction
        )
        assertEquals("Join", bogusOnly?.buttonText)
    }

    // NEW8: Arabic comma combined. Round 58
    // Area C (F13): ، is a safe list
    // separator — its dedup twin is the slash
    // list, never the unsafe ASCII comma.
    @Test
    fun arabicCommaUnsafeKeyMeetsAsciiTwin() {
        val books = BookRepository(context, db)
        assertNull(
            unsafeCombinedBookVolumeKey("جلد-3،4")
        )
        assertEquals(
            "3,4", unsafeCombinedBookVolumeKey("جلد 3,4")
        )
        assertEquals(
            books.bookDedupKey(
                BookEntry(title = "وفاء الوفا جلد 3/4")
            ),
            books.bookDedupKey(
                BookEntry(title = "وفاء الوفا جلد-3،4")
            )
        )
        assertFalse(
            books.bookDedupKey(
                BookEntry(title = "وفاء الوفا جلد-3،4")
            ) == books.bookDedupKey(
                BookEntry(title = "وفاء الوفا جلد-3،5")
            )
        )
    }

    // NEW9: izafat single letters and set
    // want-words are not name words in the
    // exact-name tie-break.
    @Test
    fun izafatAndSetWordsDoNotPenalizeExactName() {
        val books = BookRepository(context, db)
        fun entry(
            id: String,
            name: String,
            keywords: List<String>
        ) = BookEntry(
            id = id,
            title = name,
            bookName = name,
            driveUrl = "https://drive.google.com/file/d/$id",
            keywords = keywords
        )
        val keywords = listOf("bahar", "shariat")
        val longer = entry(
            "longer", "Bahar Shariat Guidebook", keywords
        )
        for (exact in listOf(
            entry("e1", "Bahar-e-Shariat", keywords),
            entry("e2", "Bahar Shariat Mukammal Set", keywords),
            entry("e3", "Bahar Shariat Poori", keywords),
            entry("e4", "Bahar Shariat All", keywords)
        )) {
            val scored = books.scoreEntries(
                listOf(longer, exact), keywords, null
            )
            assertEquals(
                exact.bookName,
                exact.id,
                scored.first().first.id
            )
        }
        val urduKeywords = listOf("بہار", "شریعت")
        val urduLonger = entry(
            "u_longer", "بہار شریعت اضافی", urduKeywords
        )
        for (exact in listOf(
            entry("u1", "بہار و شریعت", urduKeywords),
            entry(
                "u2", "بہار شریعت مکمل سیٹ تمام", urduKeywords
            ),
            entry("u3", "بہار شریعت پوری", urduKeywords)
        )) {
            val scored = books.scoreEntries(
                listOf(urduLonger, exact), urduKeywords, null
            )
            assertEquals(
                exact.bookName,
                exact.id,
                scored.first().first.id
            )
        }
    }
}
