package com.example

import android.content.Context
import androidx.compose.ui.text.LinkAnnotation
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementParser
import com.example.announcements.OrderedIdListStore
import com.example.announcements.fcmRetractKind
import com.example.announcements.fcmSyncRequested
import com.example.announcements.isValidHttpUrlWithHost
import com.example.data.local.AppDatabase
import com.example.data.local.LocalBookEntity
import com.example.data.local.boundedBookVolumeNumber
import com.example.data.local.buildAudienceDarjaQuery
import com.example.data.local.combinedBookVolumeNumbers
import com.example.data.local.normalizeBookVolume
import com.example.data.local.ordinalPairBookVolumeNumbers
import com.example.data.local.titleCombinedBookVolumeNumbers
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.GeminiBookSuggest
import com.example.qa.LocalDataSync
import com.example.qa.canonicalBookType
import com.example.qa.canonicalConfigLanguage
import com.example.qa.parseQaConfigData
import com.example.ui.components.buildLinkifiedAnnouncementBody
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 58 Area C regression tests (written, not
// run here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound58Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val now = System.currentTimeMillis()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(
            context, AppDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun books() = BookRepository(context, db)

    private fun linkUrls(body: String): List<String> {
        val linkified = buildLinkifiedAnnouncementBody(body)
        return linkified.getLinkAnnotations(0, linkified.length)
            .map { (it.item as LinkAnnotation.Url).url }
    }

    // F1: nested malformed array stamps rank 0 at
    // every depth (bracket-type stack); legit
    // nested shapes stay fresh.
    @Test
    fun arrayStampNestedMalformed() {
        fun arrayStamp(raw: String): Long? =
            OrderedIdListStore
                .boundedJsonFieldStampMax(
                    raw, setOf("timestamps"),
                    fieldDepth = 1,
                    maxScanChars = raw.length,
                    arrayStampFields =
                        setOf("timestamps")
                )["timestamps"]
        for (raw in listOf(
            "{\"timestamps\":[$now,[1:2]]}",
            "{\"timestamps\":[$now,[\"a\" \"b\"]]}",
            "{\"timestamps\":[$now,[,]]}",
            "{\"timestamps\":[[$now}]}",
            "{\"timestamps\":[{$now}]}",
            "{\"timestamps\":[$now,{x}]}",
            "{\"timestamps\":[$now,[1 2]]}",
            "{\"timestamps\":[$now,{\"a\":1 \"b\":2}]}",
            "{\"timestamps\":[$now,[1,,2]]}",
            "{\"timestamps\":[$now,{a:1]]}",
            "{\"timestamps\":[$now,[[1:2]]]}",
            // Nested stamp alone is no direct
            // element — ranks 0, never fresh.
            "{\"timestamps\":[[$now]]}"
        )) {
            assertEquals(raw, 0L, arrayStamp(raw))
        }
        for (raw in listOf(
            "{\"timestamps\":[$now,[1,2]]}",
            "{\"timestamps\":[$now,{\"a\":1}]}",
            "{\"timestamps\":[$now,[1,]]}",
            "{\"timestamps\":[$now,{\"a\":1,}]}",
            "{\"timestamps\":[$now,[[1,2]]]}",
            "{\"timestamps\":[$now,{a:[1,2]}]}",
            "{\"timestamps\":[$now,{a=>1}]}"
        )) {
            assertEquals(raw, now, arrayStamp(raw))
        }
    }

    // F2/F12: every hawala bracket stops linkify
    // and rejects in the validator.
    @Test
    fun bracketLinkifyParity() {
        for (mark in listOf(
            "\u27EA", "\u27EB", "\u2985", "\u2986",
            "\u2989", "\u298A", "\u298B", "\u298C",
            "\u298D", "\u298E", "\u298F", "\u2990",
            "\u2991", "\u2992", "\u2993", "\u2994",
            "\u2995", "\u2996", "\u2999", "\u299A",
            "\u2308", "\u2309", "\u230A", "\u230B",
            "\u2E02", "\u2E03", "\u2E04", "\u2E05",
            "\u2E09", "\u2E0A", "\u2E0C", "\u2E0D",
            "\u2E1C", "\u2E1D", "\u2E20", "\u2E21",
            "\uFD3E", "\uFD3F", "\u2997", "\u2998",
            "\u2E24", "\u2E25", "\u2E26", "\u2E27",
            "\u29D8", "\u29D9", "\u29FC", "\u29FD",
            "\u27C5", "\u27C6", "\u169B", "\u169C"
        )) {
            assertEquals(
                mark,
                listOf("https://example.com/a"),
                linkUrls(
                    "see https://example.com/a${mark}b end"
                )
            )
            assertFalse(
                mark,
                isValidHttpUrlWithHost(
                    "https://example.com/a${mark}b"
                )
            )
        }
        assertEquals(
            "کتاب",
            LocalDataSync.boundedHawalaReference(
                "\u27EAحوالہ: کتاب\u27EB"
            )
        )
    }

    // F3: FCM verbs, separators, form keys, sync
    // forms and flag values. deactivate untouched.
    @Test
    fun fcmForms() {
        for (sep in listOf(
            "!", "$", "%", "^", "&", "*", "[",
            "]", "{", "}", "<", ">", "?"
        )) {
            assertEquals(
                sep, "deleted",
                fcmRetractKind(
                    mapOf(
                        "type" to
                            "announcement${sep}deleted"
                    )
                )
            )
        }
        for (key in listOf(
            "kind", "command", "operation",
            "op", "method"
        )) {
            assertEquals(
                key, "deleted",
                fcmRetractKind(
                    mapOf(key to "deleted")
                )
            )
            assertEquals(
                key, "paused",
                fcmRetractKind(
                    mapOf(key to "paused")
                )
            )
            assertTrue(
                key,
                fcmSyncRequested(
                    mapOf(key to "sync_now")
                )
            )
        }
        for (type in listOf(
            "erase", "erased",
            "announcement_erased",
            "erase_announcement",
            "purge", "purged",
            "announcement_purged",
            "purge_announcement",
            "destroy", "destroyed",
            "announcement_destroyed",
            "destroy_announcement",
            "takedown", "take_down",
            "announcement_takedown",
            "take_down_announcement",
            "unpost", "unposted",
            "announcement_unposted",
            "unpost_announcement",
            "annul", "annulled",
            "announcement_annulled",
            "annul_announcement",
            "invalidate", "invalidated",
            "announcement_invalidated",
            "invalidate_announcement"
        )) {
            assertEquals(
                type, "deleted",
                fcmRetractKind(mapOf("type" to type))
            )
        }
        for (type in listOf(
            "mute", "muted",
            "announcement_muted",
            "mute_announcement",
            "halt", "halted",
            "announcement_halted",
            "halt_announcement",
            "shelve", "shelved",
            "announcement_shelved",
            "shelve_announcement",
            "snooze", "snoozed",
            "announcement_snoozed",
            "snooze_announcement",
            "block", "blocked",
            "announcement_blocked",
            "block_announcement",
            "lock", "locked",
            "announcement_locked",
            "lock_announcement"
        )) {
            assertEquals(
                type, "paused",
                fcmRetractKind(mapOf("type" to type))
            )
        }
        assertNull(
            fcmRetractKind(
                mapOf("type" to "deactivate")
            )
        )
        assertNull(
            fcmRetractKind(
                mapOf("type" to "announcement")
            )
        )
        for (type in listOf(
            "full_sync", "manual_sync",
            "sync_all", "pull", "download",
            "poll", "wake"
        )) {
            assertTrue(
                type,
                fcmSyncRequested(mapOf("type" to type))
            )
            assertTrue(
                type,
                fcmSyncRequested(mapOf(type to "true"))
            )
        }
        for (value in listOf(
            "go", "start", "now", "required",
            "requested", "pending", "t"
        )) {
            assertTrue(
                value,
                fcmSyncRequested(
                    mapOf("sync" to value)
                )
            )
        }
        assertFalse(
            fcmSyncRequested(mapOf("sync" to "maybe"))
        )
    }

    // F4: kebab cap twins and perDayCap kin,
    // inactive-days, is-urgent, show-once;
    // stored-copy and merge-delete parity.
    @Test
    fun capsKebabAliases() {
        fun parse(extra: Map<String, Any?>) =
            AnnouncementParser
                .parseAnnouncementDocument(
                    id = "a1",
                    data = mapOf(
                        "title" to "T", "body" to "B"
                    ) + extra,
                    allowInactiveOrExpired = true
                )
        for (key in listOf(
            "max-shows-per-day", "daily-cap",
            "max-per-day", "daily-limit",
            "max-daily-shows", "shows-per-day",
            "perDayCap", "dayCap", "maxShowsDaily"
        )) {
            assertEquals(
                key, 2,
                parse(mapOf(key to 2))?.maxShowsPerDay
            )
        }
        for (key in listOf(
            "max-shows-per-week", "weekly-cap",
            "max-per-week", "weekly-limit",
            "max-weekly-shows", "shows-per-week",
            "perWeekCap", "weekCap",
            "maxShowsWeekly"
        )) {
            assertEquals(
                key, 9,
                parse(mapOf(key to 9))?.maxShowsPerWeek
            )
        }
        assertEquals(
            7,
            parse(
                mapOf("inactive-days" to 7)
            )?.inactiveDaysThreshold
        )
        assertEquals(
            7,
            parse(
                mapOf("inactive-days-threshold" to 7)
            )?.inactiveDaysThreshold
        )
        assertTrue(
            parse(
                mapOf("is-urgent" to true)
            )?.isUrgent == true
        )
        assertTrue(
            parse(
                mapOf("show-once" to true)
            )?.showOnce == true
        )
        assertTrue(
            parse(
                mapOf("show-once-only" to true)
            )?.showOnce == true
        )
        // Stored copy carrying only aliases.
        val stored = AnnouncementItem.fromJsonObject(
            JSONObject(
                "{\"id\":\"a1\",\"title\":\"T\"," +
                    "\"body\":\"B\"," +
                    "\"max-shows-per-day\":2," +
                    "\"perWeekCap\":9," +
                    "\"is-urgent\":true," +
                    "\"show-once\":true}"
            )
        )
        assertEquals(2, stored?.maxShowsPerDay)
        assertEquals(9, stored?.maxShowsPerWeek)
        assertTrue(stored?.isUrgent == true)
        assertTrue(stored?.showOnce == true)
        // Merge write deletes every alias.
        val map = parse(emptyMap())!!
            .toFirestoreMap(nowMillis = now)
        for (key in listOf(
            "max-shows-per-day", "daily-cap",
            "perDayCap", "maxShowsDaily",
            "max-shows-per-week", "weekCap",
            "inactive-days", "is-urgent",
            "show-once", "show-once-only"
        )) {
            assertTrue(key, map.containsKey(key))
        }
    }

    // F5: plus/minus/dot/exponent parity across
    // caps, manifest and volume.
    @Test
    fun signDotExponentParity() {
        fun cap(raw: Any?): Int =
            AnnouncementParser.parseBoundedInt(
                raw, minVal = -10, maxVal = 20,
                defaultVal = 3
            )
        fun manifestInt(raw: String): Int? =
            LocalDataSync.exactManifestInt(
                JSONObject("{\"version\":\"$raw\"}"),
                "version", 0
            )
        assertEquals(2, cap("\u27952"))
        assertEquals(12, manifestInt("\u279512"))
        assertEquals(
            setOf(3, 4),
            combinedBookVolumeNumbers("jild 3\u27954")
        )
        for (mark in listOf("\u2E17", "\u2E1A")) {
            assertEquals(mark, -2, cap("${mark}2"))
            assertEquals(
                mark, -2, manifestInt("${mark}2")
            )
            assertNull(
                mark,
                books().requestedVolume(
                    "jild $mark 2"
                )
            )
            assertEquals(
                mark, setOf(3, 4, 5),
                combinedBookVolumeNumbers(
                    "jild 3${mark}5"
                )
            )
        }
        for (mark in listOf(
            "\u2218", "\u16EB", "\u2023", "\u2E2E"
        )) {
            assertEquals(mark, 2, cap("2${mark}0"))
            assertEquals(mark, 3, cap("2${mark}5"))
            assertEquals(
                mark, 12, manifestInt("12${mark}0")
            )
            assertNull(manifestInt("12${mark}5"))
            assertNull(
                mark,
                boundedBookVolumeNumber(
                    "جلد 2${mark}5"
                )
            )
            assertEquals(
                mark, 2,
                boundedBookVolumeNumber(
                    "جلد 2${mark}0"
                )
            )
        }
        for (mark in listOf(
            "\u2091", "\u1D49", "\u212F", "\u2147"
        )) {
            assertEquals(mark, 2, cap("2${mark}0"))
            assertEquals(mark, 20, cap("2${mark}1"))
            assertEquals(
                mark, 12, manifestInt("12${mark}0")
            )
        }
    }

    // F6: manifest aliases, first-present-wins.
    @Test
    fun manifestAliases() {
        val sha = "a".repeat(64)
        val alias = LocalDataSync.parseManifest(
            "{\"dataVersion\":12,\"files\":{" +
                "\"starter\":{" +
                "\"link\":\"https://example.com/s.json\"," +
                "\"size\":100,\"sha\":\"$sha\"," +
                "\"ver\":12," +
                "\"counts\":{\"qaCount\":1," +
                "\"notesCount\":2," +
                "\"booksCount\":3}}}}"
        )
        assertEquals(12, alias?.version)
        assertEquals(100, alias?.starter?.bytes)
        assertEquals(sha, alias?.starter?.sha256)
        assertEquals(1, alias?.starter?.qaCount)
        assertEquals(2, alias?.starter?.notesCount)
        assertEquals(3, alias?.starter?.booksCount)
        // entryCounts + file-level counts +
        // downloadUrl/sizeBytes/hash/fileVersion.
        val alias2 = LocalDataSync.parseManifest(
            "{\"fileVersion\":13,\"files\":{" +
                "\"starter\":{" +
                "\"downloadUrl\":" +
                "\"https://example.com/s.json\"," +
                "\"sizeBytes\":200," +
                "\"hash\":\"$sha\"," +
                "\"qaCount\":4,\"notesCount\":5," +
                "\"booksCount\":6," +
                "\"entryCounts\":{}}}}"
        )
        assertEquals(13, alias2?.version)
        assertEquals(200, alias2?.starter?.bytes)
        assertEquals(4, alias2?.starter?.qaCount)
        // href / byteCount / checksum / ver.
        val alias3 = LocalDataSync.parseManifest(
            "{\"ver\":14,\"files\":{" +
                "\"starter\":{" +
                "\"href\":\"https://example.com/s.json\"," +
                "\"byteCount\":300," +
                "\"checksum\":\"$sha\"," +
                "\"counts\":{\"qa\":1,\"notes\":2," +
                "\"books\":3,\"duroodCount\":7}}}}"
        )
        assertEquals(14, alias3?.version)
        assertEquals(300, alias3?.starter?.bytes)
        assertEquals(7, alias3?.starter?.duroodCount)
        // First present wins: a malformed
        // canonical never falls to the alias.
        assertNull(
            LocalDataSync.parseManifest(
                "{\"version\":0,\"dataVersion\":12," +
                    "\"files\":{}}"
            )
        )
        val badBytes = LocalDataSync.parseManifest(
            "{\"version\":12,\"files\":{" +
                "\"starter\":{" +
                "\"url\":\"https://example.com/s.json\"," +
                "\"bytes\":0,\"size\":100," +
                "\"sha256\":\"$sha\"," +
                "\"entries\":{\"qa\":1," +
                "\"notes\":2,\"books\":3}}}}"
        )
        assertNull(badBytes?.starter)
        assertTrue(
            badBytes?.rejectedKeys
                ?.contains("starter") == true
        )
    }

    // F7: createdAt aliases, nested shapes,
    // active-flag status/keys/strings.
    @Test
    fun createdAtAndActiveFlag() {
        val seconds = 1_767_225_600L
        val millis = seconds * 1000L
        fun created(json: String): Long =
            LocalDataSync.parseCreatedAtMillis(
                JSONObject(json)
            )
        assertEquals(
            millis,
            created("{\"created-at\":$seconds}")
        )
        for (key in listOf(
            "epoch-millis", "created-at-millis"
        )) {
            assertEquals(
                key, millis,
                created("{\"$key\":$millis}")
            )
        }
        for (key in listOf(
            "publishedAt", "uploadedAt",
            "importedAt", "createdOn",
            "dateAdded", "timestamp", "date",
            "time"
        )) {
            assertEquals(
                key, millis,
                created("{\"$key\":$seconds}")
            )
            assertEquals(
                key, millis,
                created("{\"$key\":$millis}")
            )
        }
        for (key in listOf(
            "epochSeconds", "epoch_seconds",
            "unix", "epoch", "timestampSeconds"
        )) {
            assertEquals(
                key, millis,
                created(
                    "{\"createdAt\":{\"$key\":" +
                        "$seconds}}"
                )
            )
        }
        for (key in listOf(
            "milliseconds", "ms", "epochMs",
            "timeMillis"
        )) {
            assertEquals(
                key, millis,
                created(
                    "{\"createdAt\":{\"$key\":" +
                        "$millis}}"
                )
            )
        }
        assertEquals(
            millis + 500L,
            created(
                "{\"createdAt\":{\"seconds\":" +
                    "$seconds,\"nano\":500000000}}"
            )
        )
        assertEquals(
            millis + 500L,
            created(
                "{\"createdAt\":{\"seconds\":" +
                    "$seconds," +
                    "\"nanosecond\":500000000}}"
            )
        )
        // A real stamp above a generic date wins.
        assertEquals(
            millis,
            created(
                "{\"createdAt\":$millis," +
                    "\"date\":123}"
            )
        )

        fun active(json: String): Boolean =
            LocalDataSync.parseActiveFlag(
                JSONObject(json)
            )
        for (status in listOf(
            "hidden", "suspended", "expired",
            "revoked", "void", "frozen",
            "on_hold", "on-hold"
        )) {
            assertFalse(
                status,
                active("{\"status\":\"$status\"}")
            )
        }
        for (status in listOf("visible", "approved")) {
            assertTrue(
                status,
                active("{\"status\":\"$status\"}")
            )
        }
        for (json in listOf(
            "{\"isEnabled\":false}",
            "{\"visible\":false}",
            "{\"isPublished\":false}",
            "{\"disabled\":true}",
            "{\"hidden\":true}",
            "{\"hidden\":\"hide\"}",
            "{\"disabled\":\"disable\"}",
            "{\"active\":\"n\"}",
            "{\"active\":\"f\"}",
            "{\"active\":\"hide\"}",
            "{\"active\":\"disable\"}"
        )) {
            assertFalse(json, active(json))
        }
        for (json in listOf(
            "{\"isEnabled\":true}",
            "{\"visible\":true}",
            "{\"isPublished\":true}",
            "{\"disabled\":false}",
            "{\"hidden\":false}",
            "{\"active\":\"y\"}",
            "{\"active\":\"t\"}",
            "{\"active\":\"show\"}",
            "{\"active\":\"enable\"}",
            "{}"
        )) {
            assertTrue(json, active(json))
        }
    }

    // F8: Gemini keys, string separators,
    // comment masking, shell-alias guard.
    @Test
    fun geminiKeysSeparatorsComments() {
        for (key in listOf(
            "queries", "query", "searchQuery",
            "search_query", "search", "phrases",
            "suggestions"
        )) {
            assertEquals(
                key, listOf("wuzu"),
                GeminiBookSuggest.parseUnderstood(
                    "{\"$key\":[\"wuzu\"]," +
                        "\"ids\":[\"item_1\"]}",
                    setOf("item_1")
                ).terms
            )
        }
        for (key in listOf(
            "bookIds", "book_ids", "bookId",
            "titles"
        )) {
            assertEquals(
                key, listOf("item_1"),
                GeminiBookSuggest.parseUnderstood(
                    "{\"terms\":[\"wuzu\"]," +
                        "\"$key\":[\"item_1\"]}",
                    setOf("item_1")
                ).ids
            )
        }
        for (sep in listOf(";", "|", "/", "\n")) {
            val parsed =
                GeminiBookSuggest.parseUnderstood(
                    "{\"terms\":\"wuzu${sep}namaz\"," +
                        "\"ids\":\"item_1${sep}item_2\"}",
                    setOf("item_1", "item_2")
                )
            assertEquals(
                sep, listOf("wuzu", "namaz"),
                parsed.terms
            )
            assertEquals(
                sep, listOf("item_1", "item_2"),
                parsed.ids
            )
        }
        // Shell alias never shadows real.
        assertEquals(
            listOf("wuzu"),
            GeminiBookSuggest.parseUnderstood(
                "{\"terms\":[\"...\"]," +
                    "\"queries\":[\"wuzu\"]," +
                    "\"ids\":[\"item_1\"]}",
                setOf("item_1")
            ).terms
        )
        // Comments hide shells, closers inside
        // comments never end the span.
        assertEquals(
            listOf("item_1"),
            GeminiBookSuggest.parseTitles(
                "-- [\"shell\"]\n[\"item_1\"]"
            )
        )
        assertEquals(
            listOf("item_1"),
            GeminiBookSuggest.parseTitles(
                "<!-- [\"shell\"] --> [\"item_1\"]"
            )
        )
        assertEquals(
            listOf("item_1"),
            GeminiBookSuggest.parseTitles(
                "[\"item_1\" --]\n]"
            )
        )
        assertEquals(
            listOf("item_1"),
            GeminiBookSuggest.parseTitles(
                "[\"item_1\" <!--] -->]"
            )
        )
        assertEquals(
            listOf("wuzu"),
            GeminiBookSuggest.parseUnderstood(
                "<!-- {\"terms\":[\"shell\"]} -->" +
                    " {\"terms\":[\"wuzu\"]}",
                setOf("item_1")
            ).terms
        )
        // String content is never masked.
        assertEquals(
            listOf("a--b"),
            GeminiBookSuggest.parseTitles(
                "[\"a--b\"]"
            )
        )
        assertEquals(
            listOf("http://x"),
            GeminiBookSuggest.parseTitles(
                "[\"http://x\"]"
            )
        )
    }

    // F9: darja separators, spelled numbers,
    // reversed/feminine spellings, tokens.
    @Test
    fun darjaForms() {
        for ((raw, expected) in listOf(
            "year|3" to "خاصہ اول",
            "year/3" to "خاصہ اول",
            "year_3" to "خاصہ اول",
            "year+3" to "خاصہ اول",
            "year~3" to "خاصہ اول",
            "darja|3" to "خاصہ اول",
            "darja/3" to "خاصہ اول",
            "saal_3" to "خاصہ اول",
            "saal+3" to "خاصہ اول",
            "درجہ۔۳" to "خاصہ اول",
            "درجہ/۳" to "خاصہ اول",
            "سال۔۳" to "خاصہ اول",
            "year three" to "خاصہ اول",
            "darja three" to "خاصہ اول",
            "saal teen" to "خاصہ اول",
            "year one" to "عامہ اول",
            "saal aath" to "عالمیہ دوم",
            "awwal saal" to "عامہ اول",
            "doum saal" to "عامہ دوم",
            "soum saal" to "خاصہ اول",
            "tisri saal" to "خاصہ اول",
            "chothi saal" to "خاصہ دوم",
            "panchwaan saal" to "عالیہ اول",
            "chhathwa saal" to "عالیہ دوم",
            "chhathwaan saal" to "عالیہ دوم",
            "saatwe saal" to "عالمیہ اول",
            "aathway saal" to "عالمیہ دوم"
        )) {
            assertEquals(
                raw, expected, books().parseDarja(raw)
            )
        }
        for (word in listOf(
            "tisri", "chothi", "panchwaan",
            "chhathwa", "chhathwaan", "saatwe",
            "aathway", "teen", "three"
        )) {
            assertTrue(
                word,
                books().parseSmartFilters(
                    "$word saal ki kitab", null
                ).bookTokens.none {
                    it == word || it == "saal"
                }
            )
        }
        assertNull(books().parseDarja("year|9"))
        assertNull(books().parseDarja("year nine"))
        assertNull(books().parseDarja("درجہ۔۹"))
    }

    // F10: audience and type synonyms.
    // khawateen/men/women stay out (owner).
    @Test
    fun audienceAndType() = runBlocking {
        for (word in listOf(
            "taalibaan", "taalibon", "talibon",
            "tulabaa"
        )) {
            assertEquals(
                word, "boys",
                books().parseAudience(word)
            )
            assertEquals(
                word, "boys",
                LocalDataSync
                    .canonicalImportAudience(word)
            )
        }
        for (word in listOf(
            "taalibat", "talibatein"
        )) {
            assertEquals(
                word, "girls",
                books().parseAudience(word)
            )
            assertEquals(
                word, "girls",
                LocalDataSync
                    .canonicalImportAudience(word)
            )
        }
        assertNull(books().parseAudience("khawateen"))
        assertNull(books().parseAudience("men"))
        assertNull(books().parseAudience("women"))
        db.localBookDao().insertAll(
            listOf("taalibat", "taalibaan")
                .mapIndexed { i, audience ->
                    LocalBookEntity(
                        id = "aud_$i", title = "کتاب",
                        darja = "خاصہ اول",
                        audience = audience
                    )
                }
        )
        val girlsFetched = db.localBookDao()
            .searchAudienceDarja(
                buildAudienceDarjaQuery(
                    "خاصہ اول", null, "girls",
                    BookRepository.GIRLS_AUDIENCE_WORDS,
                    50
                )
            ).map { it.id }.toSet()
        assertTrue(girlsFetched.contains("aud_0"))
        assertFalse(girlsFetched.contains("aud_1"))

        for ((raw, expected) in listOf(
            "kutub" to "book",
            "کتب" to "book",
            "kitaabein" to "book",
            "kitabon" to "book",
            "ebook" to "book",
            "e-book" to "book",
            "sharhein" to "sharh",
            "نوٹوں" to "notes",
            "سوالنامہ" to "past_paper",
            "sawalnama" to "past_paper",
            "question paper" to "past_paper",
            "question_paper" to "past_paper",
            "test paper" to "past_paper",
            "test_paper" to "past_paper"
        )) {
            assertEquals(
                raw, expected, canonicalBookType(raw)
            )
            assertEquals(
                raw, expected,
                LocalDataSync.canonicalImportType(raw)
            )
        }
        for (raw in listOf(
            "sharhein", "نوٹوں", "سوالنامہ",
            "sawalnama", "question paper",
            "test paper"
        )) {
            assertEquals(
                raw,
                canonicalBookType(raw),
                books().requestedType(raw)
            )
        }
        // Bare book words ask no hard filter.
        assertNull(books().requestedType("ebook"))
        assertNull(books().requestedType("kutub"))
        assertTrue(
            books().parseSmartFilters(
                "bahar ebook ke notes", null
            ).bookTokens.none { it == "ebook" }
        )
    }

    // F11: language spellings/prefixes, config
    // keys, string separators, ai keys.
    @Test
    fun languageForms() {
        for ((raw, expected) in listOf(
            "arabi" to "ar",
            "arbiya" to "ar",
            "urdoo" to "ur",
            "angraizi" to "en",
            "angrezee" to "en",
            "inglis" to "en",
            "language of education urdu" to "ur",
            "language of education roman urdu"
                to "ur",
            "medium of teaching urdu" to "ur",
            "medium of teaching roman urdu"
                to "ur",
            "educational language urdu" to "ur",
            "study language urdu" to "ur",
            "language of study urdu" to "ur",
            "وسيلة التدريس اردو" to "ur",
            "وسيلة التدريس رومن اردو" to "ur",
            "لغة المدرسة اردو" to "ur",
            "zarie-taleem urdu" to "ur",
            "wasila-e-taleem urdu" to "ur",
            "wasila-e-taleem roman urdu" to "ur"
        )) {
            assertEquals(
                raw, expected,
                LocalDataSync.canonicalImportLanguage(raw)
            )
            assertEquals(
                raw, expected,
                canonicalConfigLanguage(raw)
            )
        }
        assertNull(
            canonicalConfigLanguage(
                "language of education urdu class"
            )
        )
        assertNull(
            canonicalConfigLanguage(
                "educational language urdu class"
            )
        )
        for (key in listOf(
            "langs", "locales",
            "supportedLocales",
            "availableLanguages"
        )) {
            assertEquals(
                key, listOf("ur"),
                parseQaConfigData(
                    mapOf(key to listOf("urdu"))
                ).languages
            )
        }
        for (raw in listOf(
            "ur+en", "ur&en", "ur.en", "ur:en"
        )) {
            assertEquals(
                raw, listOf("ur", "en"),
                parseQaConfigData(
                    mapOf("languages" to raw)
                ).languages
            )
        }
        for (key in listOf(
            "enableAi", "ai", "geminiEnabled"
        )) {
            assertFalse(
                key,
                parseQaConfigData(
                    mapOf(key to false)
                ).aiEnabled
            )
        }
        // Canonical first present wins.
        assertTrue(
            parseQaConfigData(
                mapOf(
                    "aiEnabled" to true,
                    "ai" to false
                )
            ).aiEnabled
        )
    }

    // F12: hawala labels, separators, brackets.
    @Test
    fun hawalaLabelsSeparatorsBrackets() {
        for (raw in listOf(
            "References: کتاب",
            "Sources: کتاب",
            "Citations: کتاب",
            "Footnote: کتاب",
            "Footnotes: کتاب",
            "Endnote: کتاب",
            "Endnotes: کتاب",
            "مراجع: کتاب",
            "حوالات: کتاب",
            "حاشیہ: کتاب",
            "حواشی: کتاب",
            "References number: کتاب",
            "مراجع رقم: کتاب",
            "حواشی نمبر: کتاب"
        )) {
            assertEquals(
                raw, "کتاب",
                LocalDataSync.boundedHawalaReference(raw)
            )
        }
        for (sep in listOf(
            "\u205A", "\u205D", "\u00A6",
            "\u2016", "\u2044", "\u2E2E"
        )) {
            assertEquals(
                sep, "کتاب",
                LocalDataSync.boundedHawalaReference(
                    "حوالہ${sep}کتاب"
                )
            )
        }
        val pairs = listOf(
            "\u2997" to "\u2998",
            "\u2E24" to "\u2E25",
            "\u2E26" to "\u2E27",
            "\u29D8" to "\u29D9",
            "\u29FC" to "\u29FD",
            "\u27C5" to "\u27C6",
            "\u169B" to "\u169C"
        )
        val plainList = books().bookDedupKey(
            BookEntry(
                title = "Bahar part first and second"
            )
        )
        for ((open, close) in pairs) {
            assertEquals(
                open, "کتاب",
                LocalDataSync.boundedHawalaReference(
                    "${open}حوالہ: کتاب$close"
                )
            )
            assertEquals(
                open, plainList,
                books().bookDedupKey(
                    BookEntry(
                        title = "Bahar part " +
                            "${open}first and second$close"
                    )
                )
            )
        }
        // Bare-label content guards.
        for (raw in listOf(
            "References book is here",
            "Footnote book is here",
            "مراجع کتاب",
            "حواشی کتاب"
        )) {
            assertEquals(
                raw, raw,
                LocalDataSync.boundedHawalaReference(raw)
            )
        }
    }

    // F13: volume range spellings digit +
    // ordinal + dedup; | : ، list separators.
    @Test
    fun volumeRangeSpellingsAndLists() {
        for (raw in listOf(
            "jild 3 leker 5 tak",
            "jild 3 leyke 5 tak",
            "jild 3 leykar 5 tak",
            "jild 3 se-leker 5 tak",
            "jild 3 se-layker 5 tak",
            "jild 3 se leker 5 tak",
            "jild 3 lay-kr 5 tak",
            "jild 3 le-ker 5 tak",
            "jild 3 se-ley-ke 5 tak"
        )) {
            assertEquals(
                raw, setOf(3, 4, 5),
                combinedBookVolumeNumbers(raw)
            )
            assertNull(raw, boundedBookVolumeNumber(raw))
            assertEquals(
                raw, raw, normalizeBookVolume(raw)
            )
            assertEquals(
                raw, setOf(3, 4, 5),
                titleCombinedBookVolumeNumbers(
                    "Bahar $raw"
                )
            )
            assertEquals(
                raw, setOf(3, 4, 5),
                books().volumeNumbers(
                    BookEntry(title = "Bahar $raw")
                )
            )
            assertNull(raw, books().requestedVolume(raw))
            assertEquals(
                raw,
                books().bookDedupKey(
                    BookEntry(title = "Bahar jild 3-5")
                ),
                books().bookDedupKey(
                    BookEntry(title = "Bahar $raw")
                )
            )
        }
        for (raw in listOf(
            "hissa awwal leker soum tak",
            "hissa awwal leyke soum tak",
            "hissa awwal leykar soum tak",
            "hissa awwal se-leker soum tak",
            "hissa awwal se-layker soum tak",
            "hissa awwal se leker soum tak",
            "hissa awwal lay-kr soum tak",
            "hissa awwal le-ker soum tak",
            "hissa awwal se-ley-ke soum tak",
            "awwal leker soum tak hissa",
            "awwal se-ley-ke soum tak hissa"
        )) {
            assertEquals(
                raw, setOf(1, 2, 3),
                ordinalPairBookVolumeNumbers(raw)
            )
            assertEquals(
                raw,
                books().bookDedupKey(
                    BookEntry(
                        title = "Bahar part first-third"
                    )
                ),
                books().bookDedupKey(
                    BookEntry(
                        title = "Bahar $raw"
                    )
                )
            )
        }
        assertEquals(
            3,
            books().requestedVolume(
                "jild 3 leker aaya"
            )
        )
        for (raw in listOf(
            "jild 3 | 4",
            "jild 3: 4",
            "جلد 3،4"
        )) {
            assertEquals(
                raw, setOf(3, 4),
                combinedBookVolumeNumbers(raw)
            )
            assertNull(raw, boundedBookVolumeNumber(raw))
            assertEquals(
                raw, setOf(3, 4),
                books().volumeNumbers(
                    BookEntry(title = "Bahar $raw")
                )
            )
            assertEquals(
                raw,
                books().bookDedupKey(
                    BookEntry(title = "Bahar jild 3/4")
                ),
                books().bookDedupKey(
                    BookEntry(title = "Bahar $raw")
                )
            )
        }
        // ASCII comma stays unsafe combined.
        assertTrue(
            combinedBookVolumeNumbers("jild 3,4")
                .isEmpty()
        )
        assertNull(
            boundedBookVolumeNumber("jild 3,4")
        )
    }
}
