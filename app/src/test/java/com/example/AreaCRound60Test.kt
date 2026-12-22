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
import com.example.qa.isBookRequest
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

// Round 60 Area C regression tests (written, not
// run here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound60Test {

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

    // F1: an invalid escape in a sibling
    // string and leading garbage poison the
    // parent; legit escapes and a malformed
    // sibling parent stay scoped.
    @Test
    fun arraySiblingInvalidEscapeLeadingGarbage() {
        fun arrayStamp(
            raw: String,
            fieldDepth: Int = 1,
            maxScanChars: Int = raw.length
        ): Long? =
            OrderedIdListStore
                .boundedJsonFieldStampMax(
                    raw, setOf("timestamps"),
                    fieldDepth = fieldDepth,
                    maxScanChars = maxScanChars,
                    arrayStampFields =
                        setOf("timestamps")
                )["timestamps"] ?: 0L
        for (raw in listOf(
            "{\"x\":\"\\q\"," +
                "\"timestamps\":[$now]}",
            "{\"x\":\"\\u12G4\"," +
                "\"timestamps\":[$now]}",
            "{\"timestamps\":[$now,\"\\q\"]}",
            "{\"timestamps\":[\"\\u12G4\",$now]}",
            "{\"\\q\":1," +
                "\"timestamps\":[$now]}",
            "]{\"timestamps\":[$now]}",
            ",{\"timestamps\":[$now]}",
            "x{\"timestamps\":[$now]}"
        )) {
            assertEquals(raw, 0L, arrayStamp(raw))
        }
        for (raw in listOf(
            "{\"timestamps\":[$now]}",
            "{\"x\":\"a\\nb\"," +
                "\"timestamps\":[$now]}",
            "{\"x\":\"\\u0041\"," +
                "\"timestamps\":[$now]}",
            "{\"x\":\"a\\\\b\"," +
                "\"timestamps\":[$now]}",
            "{\"x\":\"a\\\"b\"," +
                "\"timestamps\":[$now]}"
        )) {
            assertEquals(raw, now, arrayStamp(raw))
        }
        // A malformed sibling parent poisons
        // only itself.
        assertEquals(
            now,
            arrayStamp(
                "[{\"timestamps\":[$now]}," +
                    "{\"x\":\"\\q\"," +
                    "\"timestamps\":[0]}]",
                fieldDepth = 2
            )
        )
        assertEquals(
            123L,
            arrayStamp(
                "[{\"x\":\"\\q\"," +
                    "\"timestamps\":[$now]}," +
                    "{\"timestamps\":[123]}]",
                fieldDepth = 2
            )
        )
        // A truncated scan never poisons on
        // the unclosed tail.
        val mega = "{\"timestamps\":[$now]," +
            "\"x\":\"" + "a".repeat(500) + "\"}"
        assertEquals(
            now,
            arrayStamp(
                mega,
                maxScanChars =
                    mega.indexOf(']') + 1
            )
        )
    }

    // F2: ︗︘ 〝〞 ‚„ ⹂ parity — linkify
    // stop, validator reject, hawala wrap,
    // ordinal dedup.
    @Test
    fun bracketLinkifyValidatorParity() {
        for (mark in listOf(
            "\uFE17", "\uFE18",
            "\u301D", "\u301E",
            "\u201A", "\u201E", "\u2E42"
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
        val pairs = listOf(
            "\uFE17" to "\uFE18",
            "\u301D" to "\u301E",
            "\u201E" to "\u201C",
            "\u201A" to "\u2018",
            "\u2E42" to "\u2E42"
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
        assertTrue(
            isValidHttpUrlWithHost(
                "https://example.com/a_(b)"
            )
        )
    }

    // F3: FCM delete/pause verbs, sync
    // forms, form keys, NBSP/fullwidth-
    // underscore/・ separators.
    // deactivate untouched (owner).
    @Test
    fun fcmForms() {
        for (sep in listOf("\u00A0", "\uFF3F", "\u30FB")) {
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
            "eventName", "messageName",
            "notification_type", "push_type",
            "msg_type", "request_type",
            "notificationType", "pushType",
            "msgType", "requestType"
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
        for ((base, past) in listOf(
            "obliterate" to "obliterated",
            "shred" to "shredded",
            "dispose" to "disposed",
            "eliminate" to "eliminated",
            "expunge" to "expunged",
            "rescind" to "rescinded",
            "retire" to "retired",
            "unlist" to "unlisted",
            "delist" to "delisted",
            "ban" to "banned"
        )) {
            for (type in listOf(
                base, past,
                "announcement_$past",
                "announcement_$base",
                "${base}_announcement"
            )) {
                assertEquals(
                    type, "deleted",
                    fcmRetractKind(
                        mapOf("type" to type)
                    )
                )
            }
        }
        for (type in listOf(
            "sunset", "announcement_sunset",
            "sunset_announcement"
        )) {
            assertEquals(
                type, "deleted",
                fcmRetractKind(mapOf("type" to type))
            )
        }
        for ((base, past) in listOf(
            "stop" to "stopped",
            "suppress" to "suppressed",
            "park" to "parked"
        )) {
            for (type in listOf(
                base, past,
                "announcement_$past",
                "announcement_$base",
                "${base}_announcement"
            )) {
                assertEquals(
                    type, "paused",
                    fcmRetractKind(
                        mapOf("type" to type)
                    )
                )
            }
        }
        for (base in listOf("tabled", "dormant")) {
            for (type in listOf(
                base, "announcement_$base",
                "${base}_announcement"
            )) {
                assertEquals(
                    type, "paused",
                    fcmRetractKind(
                        mapOf("type" to type)
                    )
                )
            }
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
            "sync_everything", "pull_all",
            "download_all", "fetch_updates",
            "refresh_now", "update_now",
            "force_fetch", "full_refresh",
            "deep_sync"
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
        assertFalse(
            fcmSyncRequested(mapOf("sync" to "maybe"))
        )
    }

    // F4: cap aliases and weekly twins,
    // once forms, urgent keys, targeting
    // keys; stored-copy and merge-delete
    // parity (all sites).
    @Test
    fun capsAliases() {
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
            "dailyAllowance", "maxPer24h",
            "per24hLimit", "impressionsPerDay",
            "viewsPerDay", "frequencyCapDaily",
            "daily_allowance", "max_per_24h",
            "per_24h_limit",
            "impressions_per_day",
            "views_per_day",
            "frequency_cap_daily",
            "daily-allowance", "max-per-24h",
            "per-24h-limit",
            "impressions-per-day",
            "views-per-day",
            "frequency-cap-daily"
        )) {
            assertEquals(
                key, 2,
                parse(mapOf(key to 2))?.maxShowsPerDay
            )
        }
        for (key in listOf(
            "weeklyAllowance", "maxPer7d",
            "per7dLimit", "impressionsPerWeek",
            "viewsPerWeek", "frequencyCapWeekly",
            "weekly_allowance", "max_per_7d",
            "per_7d_limit",
            "impressions_per_week",
            "views_per_week",
            "frequency_cap_weekly",
            "weekly-allowance", "max-per-7d",
            "per-7d-limit",
            "impressions-per-week",
            "views-per-week",
            "frequency-cap-weekly"
        )) {
            assertEquals(
                key, 9,
                parse(mapOf(key to 9))?.maxShowsPerWeek
            )
        }
        for (key in listOf(
            "singleUse", "oneShot",
            "displayOnce", "oncePerUser",
            "show_one_time", "single_use",
            "one_shot", "display_once",
            "once_per_user", "showOneTime",
            "single-use", "one-shot",
            "display-once", "once-per-user",
            "show-one-time"
        )) {
            assertTrue(
                key,
                parse(mapOf(key to true))?.showOnce ==
                    true
            )
        }
        for (key in listOf(
            "critical", "important",
            "high_priority", "highPriority",
            "high-priority"
        )) {
            assertTrue(
                key,
                parse(mapOf(key to true))?.isUrgent ==
                    true
            )
        }
        for (key in listOf(
            "inactiveForDays", "daysInactive",
            "inactivityDays", "lastSeenDays",
            "days_since_active",
            "inactive_for_days",
            "days_inactive", "inactivity_days",
            "last_seen_days", "daysSinceActive",
            "inactive-for-days",
            "days-inactive", "inactivity-days",
            "last-seen-days",
            "days-since-active"
        )) {
            assertEquals(
                key, 7,
                parse(
                    mapOf(
                        "targeting" to mapOf(key to 7)
                    )
                )?.inactiveDaysThreshold
            )
            assertEquals(
                key, 7,
                parse(
                    mapOf(
                        "audience" to mapOf(key to 7)
                    )
                )?.inactiveDaysThreshold
            )
            assertEquals(
                key, 7,
                parse(mapOf(key to 7))
                    ?.inactiveDaysThreshold
            )
        }
        val stored = AnnouncementItem.fromJsonObject(
            JSONObject(
                "{\"id\":\"a1\",\"title\":\"T\"," +
                    "\"body\":\"B\"," +
                    "\"dailyAllowance\":2," +
                    "\"weeklyAllowance\":9," +
                    "\"critical\":true," +
                    "\"singleUse\":true," +
                    "\"inactiveForDays\":7}"
            )
        )
        assertEquals(2, stored?.maxShowsPerDay)
        assertEquals(9, stored?.maxShowsPerWeek)
        assertTrue(stored?.isUrgent == true)
        assertTrue(stored?.showOnce == true)
        assertEquals(7, stored?.inactiveDaysThreshold)
        val map = parse(emptyMap())!!
            .toFirestoreMap(nowMillis = now)
        for (key in listOf(
            "dailyAllowance", "views_per_day",
            "frequency-cap-weekly",
            "singleUse", "show_one_time",
            "critical", "high_priority",
            "inactiveForDays",
            "days_since_active"
        )) {
            assertTrue(key, map.containsKey(key))
        }
    }

    // F5: plus/minus/dot/exponent parity
    // across caps, manifest and volume.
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
        for (mark in listOf(
            "\u271C", "\u271B", "\u2A01"
        )) {
            assertEquals(mark, 2, cap("${mark}2"))
            assertEquals(
                mark, 12, manifestInt("${mark}12")
            )
            assertEquals(
                mark, setOf(3, 4),
                combinedBookVolumeNumbers(
                    "jild 3${mark}4"
                )
            )
        }
        for (mark in listOf(
            "\u2296", "\u2238", "\u229D"
        )) {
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
            assertEquals(
                mark, setOf(1, 2, 3),
                ordinalPairBookVolumeNumbers(
                    "hissa awwal${mark}soum"
                )
            )
        }
        for (mark in listOf(
            "\u205D", "\u205A", "\u16EA"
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
        for (mark in listOf("\u1D07", "\u212E")) {
            assertEquals(mark, 2, cap("2${mark}0"))
            assertEquals(mark, 20, cap("2${mark}1"))
            assertEquals(
                mark, 12, manifestInt("12${mark}0")
            )
            assertEquals(
                mark, 2,
                boundedBookVolumeNumber(
                    "جلد 2${mark}0"
                )
            )
            assertEquals(
                mark, 20,
                boundedBookVolumeNumber(
                    "جلد 2${mark}1"
                )
            )
            assertEquals(
                mark, 20,
                books().requestedVolume(
                    "jild 2${mark}1"
                )
            )
        }
        assertEquals(
            books().bookDedupKey(
                BookEntry(title = "Bahar jild 20")
            ),
            books().bookDedupKey(
                BookEntry(
                    title = "Bahar jild 2\u1D071"
                )
            )
        )
    }

    // F6: manifest aliases, first-present.
    @Test
    fun manifestAliases() {
        val sha = "a".repeat(64)
        val alias = LocalDataSync.parseManifest(
            "{\"buildNumber\":12,\"files\":{" +
                "\"starter\":{" +
                "\"uri\":" +
                "\"https://example.com/s.json\"," +
                "\"length\":100," +
                "\"sha256Hash\":\"$sha\"," +
                "\"totals\":{\"qaEntries\":1," +
                "\"totalNotes\":2," +
                "\"books_items\":3," +
                "\"duroodEntries\":4}}}}"
        )
        assertEquals(12, alias?.version)
        assertEquals(100, alias?.starter?.bytes)
        assertEquals(sha, alias?.starter?.sha256)
        assertEquals(1, alias?.starter?.qaCount)
        assertEquals(2, alias?.starter?.notesCount)
        assertEquals(3, alias?.starter?.booksCount)
        assertEquals(4, alias?.starter?.duroodCount)
        val alias2 = LocalDataSync.parseManifest(
            "{\"manifestVersion\":13,\"files\":{" +
                "\"starter\":{" +
                "\"downloadUri\":" +
                "\"https://example.com/s.json\"," +
                "\"totalBytes\":200," +
                "\"hashValue\":\"$sha\"," +
                "\"recordCounts\":{}," +
                "\"totalQa\":4,\"notes_items\":5," +
                "\"totalBooks\":6}}}"
        )
        assertEquals(13, alias2?.version)
        assertEquals(200, alias2?.starter?.bytes)
        assertEquals(4, alias2?.starter?.qaCount)
        val alias3 = LocalDataSync.parseManifest(
            "{\"schemaVersion\":14,\"files\":{" +
                "\"starter\":{" +
                "\"cdnUrl\":" +
                "\"https://example.com/s.json\"," +
                "\"contentSize\":300," +
                "\"fingerprint\":\"$sha\"," +
                "\"file_version\":14," +
                "\"itemCounts\":{\"qa_items\":1," +
                "\"total_notes\":2," +
                "\"booksEntries\":3}}}}"
        )
        assertEquals(14, alias3?.version)
        assertEquals(300, alias3?.starter?.bytes)
        assertEquals(14, alias3?.starter?.version)
        val alias4 = LocalDataSync.parseManifest(
            "{\"data_version\":15,\"files\":{" +
                "\"starter\":{" +
                "\"assetUrl\":" +
                "\"https://example.com/s.json\"," +
                "\"fileLength\":400," +
                "\"sha256Hash\":\"$sha\"," +
                "\"entries\":{\"qa\":1," +
                "\"notes\":2,\"books\":3}}}}"
        )
        assertEquals(15, alias4?.version)
        assertEquals(400, alias4?.starter?.bytes)
        val alias5 = LocalDataSync.parseManifest(
            "{\"file_version\":16,\"files\":{" +
                "\"starter\":{" +
                "\"remoteUrl\":" +
                "\"https://example.com/s.json\"," +
                "\"byteSize\":500," +
                "\"hashValue\":\"$sha\"," +
                "\"entries\":{\"qa\":1," +
                "\"notes\":2,\"books\":3}}}}"
        )
        assertEquals(16, alias5?.version)
        assertEquals(500, alias5?.starter?.bytes)
        // First present wins.
        assertNull(
            LocalDataSync.parseManifest(
                "{\"version\":0," +
                    "\"buildNumber\":12," +
                    "\"files\":{}}"
            )
        )
        val badBytes = LocalDataSync.parseManifest(
            "{\"version\":12,\"files\":{" +
                "\"starter\":{" +
                "\"url\":\"https://example.com/s.json\"," +
                "\"bytes\":0,\"length\":100," +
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

    // F7: created aliases, nested shapes,
    // wrapper; active keys/status/strings.
    @Test
    fun createdAtAndActiveFlag() {
        val seconds = 1_767_225_600L
        val millis = seconds * 1000L
        fun created(json: String): Long =
            LocalDataSync.parseCreatedAtMillis(
                JSONObject(json)
            )
        for (key in listOf(
            "postedAt", "releasedAt",
            "issuedAt", "authoredAt",
            "writtenAt", "generatedAt",
            "savedAt", "recordedAt",
            "firstSeenAt", "posted_at",
            "first_seen_at"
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
            "epoch_micros", "timestamp_micros"
        )) {
            assertEquals(
                key, millis,
                created(
                    "{\"createdAt\":{\"$key\":" +
                        "${millis * 1000L}}}"
                )
            )
        }
        assertEquals(
            millis,
            created(
                "{\"createdAt\":{\"unix_millis\":" +
                    "$millis}}"
            )
        )
        assertEquals(
            millis,
            created(
                "{\"createdAt\":{" +
                    "\"\$timestamp\":$seconds}}"
            )
        )
        assertEquals(
            millis,
            created(
                "{\"createdAt\":{" +
                    "\"\$timestamp\":$millis}}"
            )
        )

        fun active(json: String): Boolean =
            LocalDataSync.parseActiveFlag(
                JSONObject(json)
            )
        for (status in listOf(
            "current", "operational",
            "running", "valid", "allowed",
            "shown", "displayed", "listed"
        )) {
            assertTrue(
                status,
                active("{\"status\":\"$status\"}")
            )
            assertTrue(
                status,
                active("{\"active\":\"$status\"}")
            )
        }
        for (status in listOf(
            "inactive", "blocked", "banned",
            "locked", "muted", "shelved",
            "parked", "suppressed",
            "retired", "deprecated",
            "obsolete", "stopped",
            "halted", "terminated",
            "trashed"
        )) {
            assertFalse(
                status,
                active("{\"status\":\"$status\"}")
            )
            assertFalse(
                status,
                active("{\"active\":\"$status\"}")
            )
        }
        for (key in listOf(
            "isShown", "isDisplayed",
            "isListed", "shown",
            "displayed", "listed"
        )) {
            assertFalse(
                key, active("{\"$key\":false}")
            )
            assertTrue(
                key, active("{\"$key\":true}")
            )
        }
        for (key in listOf(
            "blocked", "isBlocked",
            "banned", "isLocked",
            "suppressed"
        )) {
            assertFalse(
                key, active("{\"$key\":true}")
            )
            assertTrue(
                key, active("{\"$key\":false}")
            )
        }
        assertTrue(active("{}"))
    }

    // F8: Gemini comment masking, keys,
    // string separators.
    @Test
    fun geminiCommentsKeysSeparators() {
        for (raw in listOf(
            "/+ [\"shell\"] +/ [\"item_1\"]",
            "{# [\"shell\"] #} [\"item_1\"]",
            "{/* [\"shell\"] */} [\"item_1\"]",
            "<%-- [\"shell\"] --%> [\"item_1\"]",
            "--[[ [\"shell\"] ]] [\"item_1\"]",
            "=begin\n[\"shell\"]\n=cut\n[\"item_1\"]",
            "! [\"shell\"]\n[\"item_1\"]",
            "\u235D [\"shell\"]\n[\"item_1\"]",
            "[\"item_1\" /+] +/]",
            "[\"item_1\" {#] #}]",
            "[\"item_1\" {/*] */}]",
            "[\"item_1\" <%--] --%>]",
            "[\"item_1\" --[[ ] ]] ]",
            "[\"item_1\" !]\n]",
            "[\"item_1\" \u235D]\n]"
        )) {
            assertEquals(
                raw, listOf("item_1"),
                GeminiBookSuggest.parseTitles(raw)
            )
        }
        // String content is never masked.
        for (raw in listOf(
            "a!b", "a/+b", "a{#b", "a<%--b"
        )) {
            assertEquals(
                raw, listOf(raw),
                GeminiBookSuggest.parseTitles(
                    "[\"$raw\"]"
                )
            )
        }
        for (key in listOf(
            "topics", "subjects",
            "categories", "labels", "names",
            "searchKeywords", "queryTerms"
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
            "selectedTitles", "chosenIds",
            "rankedIds", "orderedIds",
            "recommendations", "items",
            "entries", "suggestedBooks",
            "matchedIds"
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
        // A shell alias never shadows a real
        // one behind it.
        assertEquals(
            listOf("item_1"),
            GeminiBookSuggest.parseUnderstood(
                "{\"terms\":[\"wuzu\"]," +
                    "\"items\":[\"...\"]," +
                    "\"matchedIds\":[\"item_1\"]}",
                setOf("item_1")
            ).ids
        )
        for (sep in listOf(
            "+", "&", "*", ":", "~", "^",
            "\\", "\uFF0C", "\uFF1A",
            "\uFF5C", "\uFF0F"
        )) {
            val jsonSep =
                if (sep == "\\") "\\\\" else sep
            val parsed =
                GeminiBookSuggest.parseUnderstood(
                    "{\"terms\":\"wuzu${jsonSep}namaz\"," +
                        "\"ids\":\"item_1${jsonSep}item_2\"}",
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
    }

    // F9: darja separators, pehla/dusra/
    // teesra darja, Urdu spelled numbers,
    // saal spellings, year number: three.
    @Test
    fun darjaForms() {
        for ((raw, expected) in listOf(
            "year\$3" to "خاصہ اول",
            "year!3" to "خاصہ اول",
            "year?3" to "خاصہ اول",
            "year^3" to "خاصہ اول",
            "year\\3" to "خاصہ اول",
            "darja\$3" to "خاصہ اول",
            "saal!3" to "خاصہ اول",
            "درجہ\$۳" to "خاصہ اول",
            "سال?۳" to "خاصہ اول",
            "pehla darja" to "عامہ اول",
            "pehli darja" to "عامہ اول",
            "dusra darja" to "عامہ دوم",
            "teesra darja" to "خاصہ اول",
            "teesri darja" to "خاصہ اول",
            "سال ایک" to "عامہ اول",
            "سال دو" to "عامہ دوم",
            "سال تین" to "خاصہ اول",
            "سال چار" to "خاصہ دوم",
            "سال پانچ" to "عالیہ اول",
            "سال چھ" to "عالیہ دوم",
            "سال سات" to "عالمیہ اول",
            "سال آٹھ" to "عالمیہ دوم",
            "درجہ تین" to "خاصہ اول",
            "درجہ نمبر تین" to "خاصہ اول",
            "chhatvin saal" to "عالیہ دوم",
            "chhathvin saal" to "عالیہ دوم",
            "panchveen saal" to "عالیہ اول",
            "saatveen saal" to "عالمیہ اول",
            "aathveen saal" to "عالمیہ دوم",
            "year number: three" to "خاصہ اول",
            "year number:three" to "خاصہ اول",
            "saal number: teen" to "خاصہ اول"
        )) {
            assertEquals(
                raw, expected, books().parseDarja(raw)
            )
        }
        for (word in listOf(
            "chhatvin", "chhathvin",
            "panchveen", "saatveen",
            "aathveen"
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
        assertTrue(
            books().parseSmartFilters(
                "سال تین کی کتاب", null
            ).bookTokens.none {
                it == "سال" || it == "تین"
            }
        )
        assertNull(books().parseDarja("year\$9"))
        assertNull(books().parseDarja("سال نو"))
    }

    // F10: audience and type synonyms,
    // BOOK_WORDS parity. khawateen/men/
    // women and bare kitaab stay out.
    @Test
    fun audienceAndType() = runBlocking {
        for (word in listOf(
            "طالبوں", "طلباء", "tulbaa",
            "taalba", "talbaan", "ladkay",
            "larkey"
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
            "طالباتوں", "بناتوں",
            "talibaton", "taalibaton",
            "banaton", "banaaton",
            "بچیاں", "بچیوں"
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
            listOf("طالباتوں", "طالبوں")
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
            "risala" to "book",
            "risalay" to "book",
            "risale" to "book",
            "risalon" to "book",
            "رسالہ" to "book",
            "رسالے" to "book",
            "رسالوں" to "book",
            "majmua" to "book",
            "مجموعہ" to "book",
            "hashiya" to "sharh",
            "hashiye" to "sharh",
            "حاشیہ" to "sharh",
            "حاشیے" to "sharh",
            "matan" to "book",
            "mutun" to "book",
            "متن" to "book",
            "متون" to "book",
            "kitabcha" to "book",
            "کتابچہ" to "book",
            "guidebook" to "guide",
            "handbook" to "guide",
            "manual" to "guide",
            "workbook" to "book",
            "textbook" to "book",
            "pamphlet" to "book",
            "booklet" to "book"
        )) {
            assertEquals(
                raw, expected, canonicalBookType(raw)
            )
            assertEquals(
                raw, expected,
                LocalDataSync.canonicalImportType(raw)
            )
            assertTrue(raw, isBookRequest(raw))
        }
        for (raw in listOf(
            "hashiya", "حاشیہ",
            "guidebook", "handbook", "manual"
        )) {
            assertEquals(
                raw,
                canonicalBookType(raw),
                books().requestedType(raw)
            )
        }
        // Bare book words ask no hard filter.
        assertNull(books().requestedType("risala"))
        assertNull(books().requestedType("kitaab"))
        assertTrue(
            books().parseSmartFilters(
                "bahar risala ke notes", null
            ).bookTokens.none { it == "risala" }
        )
    }

    // F11: language prefixes/spellings,
    // config keys, ai keys, separators.
    @Test
    fun languageForms() {
        for ((raw, expected) in listOf(
            "medium of study urdu" to "ur",
            "medium of schooling urdu" to "ur",
            "medium of study roman urdu"
                to "ur",
            "schooling language urdu" to "ur",
            "course language urdu" to "ur",
            "curriculum language urdu" to "ur",
            "textbook language urdu" to "ur",
            "learning language urdu" to "ur",
            "education language urdu" to "ur",
            "study medium urdu" to "ur",
            "learning medium urdu" to "ur",
            "school medium urdu" to "ur",
            "class medium urdu" to "ur",
            "taleem ki zuban urdu" to "ur",
            "taleem ki zuban roman urdu"
                to "ur",
            "urduh" to "ur",
            "ordhu" to "ur",
            "ingliss" to "en",
            "englis" to "en",
            "arabbi" to "ar"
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
        assertEquals(
            "ps",
            LocalDataSync
                .canonicalImportLanguage("pashtoo")
        )
        assertNull(
            canonicalConfigLanguage(
                "medium of study urdu class"
            )
        )
        assertNull(
            canonicalConfigLanguage(
                "taleem ki zuban urdu class"
            )
        )
        for (key in listOf(
            "enabledLanguages",
            "languageOptions", "localeCodes",
            "supported_language",
            "availableLocales"
        )) {
            assertEquals(
                key, listOf("ur"),
                parseQaConfigData(
                    mapOf(key to listOf("urdu"))
                ).languages
            )
        }
        for (key in listOf(
            "aiOn", "geminiOn",
            "enableGemini", "ai_switch"
        )) {
            assertFalse(
                key,
                parseQaConfigData(
                    mapOf(key to false)
                ).aiEnabled
            )
        }
        assertTrue(
            parseQaConfigData(
                mapOf(
                    "aiEnabled" to true,
                    "aiOn" to false
                )
            ).aiEnabled
        )
        for (raw in listOf(
            "ur^en", "ur!en", "ur?en", "ur\$en"
        )) {
            assertEquals(
                raw, listOf("ur", "en"),
                parseQaConfigData(
                    mapOf("languages" to raw)
                ).languages
            )
        }
    }

    // F12: hawala labels and separators.
    @Test
    fun hawalaLabelsSeparators() {
        for (raw in listOf(
            "Works cited: کتاب",
            "Further reading: کتاب",
            "Reference list: کتاب",
            "Literature: کتاب",
            "Cf: کتاب",
            "cf: کتاب",
            "Cf. کتاب",
            "ibid: کتاب",
            "op cit: کتاب",
            "op. cit. کتاب",
            "loc cit: کتاب",
            "loc. cit. کتاب",
            "قائمة المصادر: کتاب",
            "فہرست مصادر: کتاب",
            "مصادر و مراجع: کتاب",
            "انظر: کتاب",
            "راجع: کتاب",
            "دیکھیں: کتاب",
            "ملاحظہ: کتاب",
            "Works cited number: کتاب",
            "Reference list number: کتاب",
            "قائمة المصادر رقم: کتاب",
            "ملاحظہ نمبر: کتاب"
        )) {
            assertEquals(
                raw, "کتاب",
                LocalDataSync.boundedHawalaReference(raw)
            )
        }
        for (sep in listOf(
            "\u2020", "\u2021", "\u00A7",
            "\u00B6", "\u203B", "\u2042",
            "\u30FB", "\uFF65"
        )) {
            assertEquals(
                sep, "کتاب",
                LocalDataSync.boundedHawalaReference(
                    "حوالہ${sep}کتاب"
                )
            )
        }
        // Bare-label content guards.
        for (raw in listOf(
            "Literature book is here",
            "Cf book is here",
            "انظر کتاب",
            "ملاحظہ کتاب"
        )) {
            assertEquals(
                raw, raw,
                LocalDataSync.boundedHawalaReference(raw)
            )
        }
    }

    // F13: volume range spellings digit +
    // ordinal + dedup; ・ ‣ † * × ÷ _ ^ #
    // @ = \\ lists.
    @Test
    fun volumeRangeSpellingsAndLists() {
        for (raw in listOf(
            "jild 3 layker 5 tak",
            "jild 3 leykr 5 tak",
            "jild 3 se leykr 5 tak",
            "jild 3 se-lekar 5 tak",
            "jild 3 se-layke 5 tak",
            "jild 3 se-leyke 5 tak",
            "jild 3 ley-ke 5 tak",
            "jild 3 se ley kar 5 tak"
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
            "hissa awwal layker soum tak",
            "hissa awwal leykr soum tak",
            "hissa awwal se leykr soum tak",
            "hissa awwal se-lekar soum tak",
            "hissa awwal se-layke soum tak",
            "hissa awwal se-leyke soum tak",
            "hissa awwal ley-ke soum tak",
            "hissa awwal se ley kar soum tak",
            "awwal ley-ke soum tak hissa"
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
                "jild 3 layker aaya"
            )
        )
        for (sep in listOf(
            "\u30FB", "\u2023", "\u2020",
            "*", "\u00D7", "\u00F7", "_",
            "^", "#", "@", "=", "\\"
        )) {
            val raw = "jild 3${sep}4"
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
            assertNull(raw, books().requestedVolume(raw))
            assertEquals(
                raw,
                books().bookDedupKey(
                    BookEntry(title = "Bahar jild 3/4")
                ),
                books().bookDedupKey(
                    BookEntry(title = "Bahar $raw")
                )
            )
            assertEquals(
                raw, setOf(1, 3),
                ordinalPairBookVolumeNumbers(
                    "hissa awwal${sep}soum"
                )
            )
            assertEquals(
                raw,
                books().bookDedupKey(
                    BookEntry(
                        title = "Bahar part first/third"
                    )
                ),
                books().bookDedupKey(
                    BookEntry(
                        title = "Bahar hissa awwal${sep}soum"
                    )
                )
            )
        }
        // Integral decimal beside a zero and
        // the ASCII comma stay as before.
        assertEquals(
            2,
            boundedBookVolumeNumber("جلد 2\u30FB0")
        )
        assertEquals(
            2,
            boundedBookVolumeNumber("جلد 2\u20230")
        )
        assertTrue(
            combinedBookVolumeNumbers("jild 3,4")
                .isEmpty()
        )
    }
}
