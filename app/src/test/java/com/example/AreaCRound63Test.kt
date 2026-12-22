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
import com.example.groups.CopyInviteLinkOutcome
import com.example.groups.GroupRepository
import com.example.groups.InviteLink
import com.example.groups.ShareInviteOutcome
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.GeminiBookSuggest
import com.example.qa.LocalDataSync
import com.example.qa.canonicalBookType
import com.example.qa.isBookRequest
import com.example.qa.parseQaConfigData
import com.example.ui.components.buildLinkifiedAnnouncementBody
import com.example.ui.screens.extractCopyableInviteLink
import com.example.ui.screens.inviteLinkChipLabel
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

// Round 63 Area C regression tests (written, not
// run here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound63Test {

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

    // F1: a scalar stamp in a garbage
    // parent poisons like the array
    // stamp — every field, garbage
    // whole; legit / comment /
    // truncated stay, a malformed
    // sibling poisons only itself.
    @Test
    fun scalarStampPoison() {
        fun stamps(
            raw: String,
            maxScanChars: Int = raw.length,
            fieldDepth: Int = 1
        ): Map<String, Long> =
            OrderedIdListStore
                .boundedJsonFieldStampMax(
                    raw,
                    setOf(
                        "lastShownAtMillis",
                        "timestamps"
                    ),
                    fieldDepth = fieldDepth,
                    maxScanChars = maxScanChars,
                    arrayStampFields =
                        setOf("timestamps")
                )
        for (raw in listOf(
            "{\"lastShownAtMillis\":$now," +
                "\"timestamps\":[$now]} garbage",
            "{\"lastShownAtMillis\":$now}" +
                "{\"x\":1}",
            "{\"x\":1 " +
                "\"lastShownAtMillis\":$now}",
            "{\"lastShownAtMillis\":$now " +
                "\"x\":1}",
            "{\"lastShownAtMillis\":[1:2]," +
                "\"lastShownAtMillis\":$now}",
            "garbage{\"lastShownAtMillis\":" +
                "$now}",
            "{\"lastShownAtMillis\":$now}}",
            "{\"lastShownAtMillis\":$now} true"
        )) {
            val result = stamps(raw)
            assertEquals(
                raw, 0L,
                result["lastShownAtMillis"]
            )
            assertEquals(
                raw, 0L,
                result["timestamps"] ?: 0L
            )
        }
        // Scalar-only scan (no array field
        // named) poisons too.
        assertEquals(
            0L,
            OrderedIdListStore
                .boundedJsonFieldStampMax(
                    "{\"lastShownAtMillis\":" +
                        "$now} extra",
                    setOf("lastShownAtMillis"),
                    fieldDepth = 1,
                    maxScanChars = 200
                )["lastShownAtMillis"]
        )
        for (raw in listOf(
            "{\"lastShownAtMillis\":$now," +
                "\"timestamps\":[$now]}",
            "{\"lastShownAtMillis\":$now}   ",
            "{\"lastShownAtMillis\":$now}" +
                " // note",
            "{\"lastShownAtMillis\":$now}" +
                " /* note */"
        )) {
            assertEquals(
                raw, now,
                stamps(raw)["lastShownAtMillis"]
            )
        }
        val mega = "{\"lastShownAtMillis\":" +
            "$now} garbage"
        assertEquals(
            now,
            stamps(
                mega,
                maxScanChars =
                    mega.indexOf('}') + 1
            )["lastShownAtMillis"]
        )
        // A malformed sibling parent
        // poisons only itself.
        assertEquals(
            now,
            stamps(
                "[{\"lastShownAtMillis\":$now}," +
                    "{\"x\":1 " +
                    "\"lastShownAtMillis\":" +
                    "$now}]",
                fieldDepth = 2
            )["lastShownAtMillis"]
        )
    }

    // F2: U+2761-U+2767 parity —
    // linkify stop, validator reject.
    // Hearts are no bracket pair:
    // no hawala wrap, no ordinal
    // dedup strip.
    @Test
    fun bracketHeartParity() {
        for (mark in listOf(
            "\u2761", "\u2762", "\u2763",
            "\u2764", "\u2765", "\u2766",
            "\u2767"
        )) {
            assertEquals(
                mark,
                listOf("https://example.com/a"),
                linkUrls(
                    "see https://example.com/a" +
                        "${mark}b end"
                )
            )
            assertFalse(
                mark,
                isValidHttpUrlWithHost(
                    "https://example.com/a" +
                        "${mark}b"
                )
            )
            val raw = "${mark}حوالہ: کتاب$mark"
            assertEquals(
                mark, raw,
                LocalDataSync
                    .boundedHawalaReference(raw)
            )
        }
        assertTrue(
            isValidHttpUrlWithHost(
                "https://example.com/a_(b)"
            )
        )
    }

    // F3: FCM separators, delete
    // verbs, sync forms/flags, flag
    // values. deactivate untouched
    // (owner).
    @Test
    fun fcmForms() {
        for (sep in listOf(
            "\u1680", "\u2028", "\u2029",
            "\u3001", "\uFF01", "\uFF1F",
            "\uFF1A", "\uFF1B", "\uFF0C",
            "\uFF5C", "\uFF3C", "\u2022",
            "\u2026", "\u061F", "\u060C"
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
        for ((base, past) in listOf(
            "vaporise" to "vaporised",
            "incinerate" to "incinerated",
            "disintegrate" to "disintegrated",
            "pulverize" to "pulverized",
            "atomize" to "atomized"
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
        assertNull(
            fcmRetractKind(
                mapOf("type" to "deactivate")
            )
        )
        for (type in listOf(
            "pull_data", "update_data",
            "fetch_data", "download_data"
        )) {
            assertTrue(
                type,
                fcmSyncRequested(
                    mapOf("type" to type)
                )
            )
            assertTrue(
                type,
                fcmSyncRequested(
                    mapOf(type to "true")
                )
            )
        }
        for (value in listOf(
            "immediately", "urgent", "force"
        )) {
            assertTrue(
                value,
                fcmSyncRequested(
                    mapOf("sync" to value)
                )
            )
        }
        assertFalse(
            fcmSyncRequested(
                mapOf("sync" to "maybe")
            )
        )
    }

    // F4: cap aliases and weekly
    // twins, once forms, urgent keys,
    // targeting keys; stored-copy and
    // merge-delete parity (all sites,
    // snake/kebab).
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
            "dailyImpressions", "daily_impressions", "daily-impressions",
            "dailyViews", "daily_views", "daily-views",
            "dailyShows", "daily_shows", "daily-shows",
            "limitDaily", "limit_daily", "limit-daily",
            "capDaily", "cap_daily", "cap-daily"
        )) {
            assertEquals(
                key, 2,
                parse(mapOf(key to 2))?.maxShowsPerDay
            )
        }
        for (key in listOf(
            "weeklyImpressions", "weekly_impressions", "weekly-impressions",
            "weeklyViews", "weekly_views", "weekly-views",
            "weeklyShows", "weekly_shows", "weekly-shows",
            "limitWeekly", "limit_weekly", "limit-weekly",
            "capWeekly", "cap_weekly", "cap-weekly"
        )) {
            assertEquals(
                key, 9,
                parse(mapOf(key to 9))?.maxShowsPerWeek
            )
        }
        for (key in listOf(
            "showOnlyOnce", "show_only_once", "show-only-once",
            "oneShow", "one_show", "one-show",
            "onlyOneShow", "only_one_show", "only-one-show",
            "displayOneTime", "display_one_time", "display-one-time",
            "oneTimeDisplay", "one_time_display", "one-time-display"
        )) {
            assertTrue(
                key,
                parse(mapOf(key to true))?.showOnce ==
                    true
            )
        }
        for (key in listOf(
            "urgentPriority", "urgent_priority", "urgent-priority",
            "priorityCritical", "priority_critical", "priority-critical",
            "emergencyFlag", "emergency_flag", "emergency-flag",
            "criticalFlag", "critical_flag", "critical-flag"
        )) {
            assertTrue(
                key,
                parse(mapOf(key to true))?.isUrgent ==
                    true
            )
        }
        for (key in listOf(
            "daysAbsent", "days_absent", "days-absent",
            "offlineDays", "offline_days", "offline-days",
            "daysOffline", "days_offline", "days-offline",
            "idleForDays", "idle_for_days", "idle-for-days"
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
                    "\"dailyImpressions\":2," +
                    "\"weeklyViews\":9," +
                    "\"urgentPriority\":true," +
                    "\"showOnlyOnce\":true," +
                    "\"daysAbsent\":7}"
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
            "dailyImpressions", "daily_views",
            "weekly-shows", "showOnlyOnce",
            "one_show", "urgentPriority",
            "critical-flag", "daysAbsent",
            "idle_for_days"
        )) {
            assertTrue(key, map.containsKey(key))
        }
    }

    // F5: exponent / plus parity
    // across caps, manifest and
    // volume. U+24E0 / U+1D4A are
    // not e (owner).
    @Test
    fun signExponentParity() {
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
            "\u1D49", "\u212F", "\u2147",
            "\uFF45", "\uFF25"
        )) {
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
                    title = "Bahar jild 2\u1D491"
                )
            )
        )
        for (mark in listOf(
            "\u207A", "\u208A", "\uFE62",
            "\uFF0B"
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
            assertNull(
                mark,
                boundedBookVolumeNumber(
                    "jild 3${mark}4"
                )
            )
            assertNull(
                mark,
                books().requestedVolume(
                    "jild 3${mark}4"
                )
            )
        }
        // Circled e / schwa never read
        // as the exponent letter
        // (owner decision).
        for (mark in listOf("\u24E0", "\u1D4A")) {
            assertNull(manifestInt("12${mark}0"))
            assertNull(
                mark,
                boundedBookVolumeNumber(
                    "جلد 2${mark}0"
                )
            )
        }
    }

    // F6: manifest aliases, kebab
    // twins, first-present-wins.
    @Test
    fun manifestAliases() {
        val sha = "a".repeat(64)
        val alias = LocalDataSync.parseManifest(
            "{\"version\":12,\"files\":{" +
                "\"starter\":{" +
                "\"dataUrl\":" +
                "\"https://example.com/s.json\"," +
                "\"contentBytes\":100," +
                "\"sha256Digest\":\"$sha\"," +
                "\"recordTotals\":{\"qa\":1," +
                "\"notes\":2,\"books\":3}}}}"
        )
        assertEquals(100, alias?.starter?.bytes)
        assertEquals(sha, alias?.starter?.sha256)
        assertEquals(1, alias?.starter?.qaCount)
        assertEquals(3, alias?.starter?.booksCount)
        val kebab = LocalDataSync.parseManifest(
            "{\"version\":12,\"files\":{" +
                "\"starter\":{" +
                "\"file-url\":" +
                "\"https://example.com/s.json\"," +
                "\"content-length\":200," +
                "\"fileSha256\":\"$sha\"," +
                "\"entry_counts\":{\"qa\":1," +
                "\"notes\":2,\"books\":3}}}}"
        )
        assertEquals(200, kebab?.starter?.bytes)
        val kebab2 = LocalDataSync.parseManifest(
            "{\"version\":12,\"files\":{" +
                "\"starter\":{" +
                "\"source-url\":" +
                "\"https://example.com/s.json\"," +
                "\"dataBytes\":300," +
                "\"contentSha256\":\"$sha\"," +
                "\"entry-counts\":{\"qa\":1," +
                "\"notes\":2,\"books\":3}}}}"
        )
        assertEquals(300, kebab2?.starter?.bytes)
        for ((urlKey, byteKey) in listOf(
            "contentLink" to "downloadBytes",
            "bundleLink" to "content_bytes",
            "packageLink" to "data-bytes",
            "content_link" to "download-bytes"
        )) {
            val parsed = LocalDataSync.parseManifest(
                "{\"version\":12,\"files\":{" +
                    "\"starter\":{" +
                    "\"$urlKey\":" +
                    "\"https://example.com/s.json\"," +
                    "\"$byteKey\":400," +
                    "\"sha256\":\"$sha\"," +
                    "\"itemTotals\":{\"qa\":1," +
                    "\"notes\":2,\"books\":3}}}}"
            )
            assertEquals(
                urlKey, 400, parsed?.starter?.bytes
            )
        }
        val entryCount = LocalDataSync.parseManifest(
            "{\"version\":12,\"files\":{" +
                "\"starter\":{" +
                "\"url\":\"https://example.com/s.json\"," +
                "\"bytes\":100," +
                "\"sha256\":\"$sha\"," +
                "\"entry_count\":{\"qa\":1," +
                "\"notes\":2,\"books\":3}}}}"
        )
        assertEquals(100, entryCount?.starter?.bytes)
        // First present wins.
        val badBytes = LocalDataSync.parseManifest(
            "{\"version\":12,\"files\":{" +
                "\"starter\":{" +
                "\"url\":\"https://example.com/s.json\"," +
                "\"bytes\":0,\"contentBytes\":100," +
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

    // F7: created kebab twins;
    // active published/approved
    // values, dash/space normalise,
    // bare inverse keys, activeFlag
    // keys.
    @Test
    fun createdAtAndActiveFlag() {
        val seconds = 1_767_225_600L
        val millis = seconds * 1000L
        fun created(json: String): Long =
            LocalDataSync.parseCreatedAtMillis(
                JSONObject(json)
            )
        for (key in listOf(
            "published-at", "uploaded-at",
            "imported-at", "created-on",
            "inserted-at", "added-at",
            "creation-time", "date-created",
            "unix-time", "epoch-time",
            "posted-at", "released-at",
            "issued-at", "authored-at",
            "written-at", "generated-at",
            "saved-at", "recorded-at",
            "first-seen-at", "submitted-at",
            "originated-at", "time-created"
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

        fun active(json: String): Boolean =
            LocalDataSync.parseActiveFlag(
                JSONObject(json)
            )
        for (value in listOf(
            "published", "approved",
            "in-operation", "on air",
            "in operation", "on-air"
        )) {
            assertTrue(
                value,
                active("{\"active\":\"$value\"}")
            )
            assertTrue(
                value,
                active("{\"status\":\"$value\"}")
            )
        }
        for (value in listOf(
            "removed", "draft", "offline",
            "archived"
        )) {
            assertFalse(
                value,
                active("{\"active\":\"$value\"}")
            )
            assertFalse(
                value, active("{\"$value\":true}")
            )
            assertTrue(
                value, active("{\"$value\":false}")
            )
        }
        for (key in listOf(
            "activeFlag", "active_flag",
            "active-flag", "isActiveFlag",
            "is_active_flag",
            "is-active-flag",
            "enabled-flag", "live-flag",
            "available-flag",
            "currently-active"
        )) {
            assertFalse(
                key, active("{\"$key\":false}")
            )
            assertTrue(
                key, active("{\"$key\":true}")
            )
        }
        assertTrue(active("{}"))
    }

    // F8: Gemini nested /* */,
    // ERB/EJS/Razor/Velocity/
    // Freemarker/Mustache/pod
    // comments, kebab + new keys,
    // string separators. ASCII dot
    // stays one value.
    @Test
    fun geminiCommentsKeysSeparators() {
        for (raw in listOf(
            "/* [\"shell\"] /* [\"x\"] */ " +
                "[\"shell3\"] */ [\"item_1\"]",
            "<%# [\"shell\"] %> [\"item_1\"]",
            "@* [\"shell\"] *@ [\"item_1\"]",
            "#* [\"shell\"] *# [\"item_1\"]",
            "<#-- [\"shell\"] --> [\"item_1\"]",
            "{{! [\"shell\"] }} [\"item_1\"]",
            "=pod\n[\"shell\"]\n=cut\n" +
                "[\"item_1\"]",
            "[\"item_1\" /* ] */]",
            "[\"item_1\" <%#] %>]",
            "[\"item_1\" @*] *@]",
            "[\"item_1\" #*] *#]",
            "[\"item_1\" <#--] -->]",
            "[\"item_1\" {{!] }}]"
        )) {
            assertEquals(
                raw, listOf("item_1"),
                GeminiBookSuggest.parseTitles(raw)
            )
        }
        // String content is never masked.
        for (raw in listOf(
            "a/*b", "a<%#b", "a@*b",
            "a#*b", "a<#--b", "a{{!b"
        )) {
            assertEquals(
                raw, listOf(raw),
                GeminiBookSuggest.parseTitles(
                    "[\"$raw\"]"
                )
            )
        }
        for (key in listOf(
            "keyPhrases", "searchWords",
            "relevantTerms", "key_phrases",
            "search_words",
            "relevant_terms", "key-phrases",
            "search-words",
            "relevant-terms",
            "search-terms", "search-query",
            "search-keywords",
            "query-terms",
            "query-keywords",
            "search-phrases", "key-terms"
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
            "recommendedTitles", "bestIds",
            "bestTitles", "foundIds",
            "pickedIds",
            "recommended_titles",
            "best_ids", "best_titles",
            "found_ids", "picked_ids",
            "recommended-titles",
            "best-ids", "best-titles",
            "found-ids", "picked-ids",
            "suggested-ids",
            "recommended-ids",
            "ranked-titles",
            "ordered-titles", "top-ids",
            "relevant-ids",
            "relevant-titles",
            "matching-ids", "final-ids",
            "output-ids", "item-ids",
            "book-ids"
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
        for (sep in listOf(
            "\uFF06", "\uFF0A", "\uFF5E",
            "\uFF3E", "\uFF3C", "<", ">",
            "`", "\u2023", "\u30FB",
            "\u2026"
        )) {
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
        val dotted =
            GeminiBookSuggest.parseUnderstood(
                "{\"terms\":\"wuzu.namaz\"," +
                    "\"ids\":\"item_1.item_2\"}",
                setOf("item_1", "item_2")
            )
        assertEquals(
            listOf("wuzu.namaz"), dotted.terms
        )
        assertTrue(dotted.ids.isEmpty())
    }

    // F9: darja ordinal spellings
    // with darja.
    @Test
    fun darjaForms() {
        for ((raw, expected) in listOf(
            "chothe darja" to "خاصہ دوم",
            "chothi darja" to "خاصہ دوم",
            "paanchwa darja" to "عالیہ اول",
            "paanchwe darja" to "عالیہ اول",
            "paanchvi darja" to "عالیہ اول",
            "paanchwan darja" to "عالیہ اول",
            "panchway darja" to "عالیہ اول",
            "panchvin darja" to "عالیہ اول",
            "chhathwa darja" to "عالیہ دوم",
            "chhathwaan darja" to "عالیہ دوم",
            "saatwe darja" to "عالمیہ اول",
            "saatway darja" to "عالمیہ اول",
            "saatvi darja" to "عالمیہ اول",
            "saatvin darja" to "عالمیہ اول",
            "saatwaan darja" to "عالمیہ اول",
            "aathway darja" to "عالمیہ دوم",
            "aathvi darja" to "عالمیہ دوم",
            "aathvin darja" to "عالمیہ دوم",
            "aathwaan darja" to "عالمیہ دوم"
        )) {
            assertEquals(
                raw, expected, books().parseDarja(raw)
            )
        }
        for (word in listOf(
            "chothe", "chothi", "paanchwa",
            "paanchwe", "paanchvi",
            "paanchwan", "panchway",
            "panchvin", "chhathwa",
            "chhathwaan", "saatwe",
            "saatway", "saatvi", "saatvin",
            "saatwaan", "aathway",
            "aathvi", "aathvin", "aathwaan"
        )) {
            assertTrue(
                word,
                books().parseSmartFilters(
                    "$word darja ki kitab", null
                ).bookTokens.none {
                    it == word || it == "darja"
                }
            )
        }
    }

    // F10: audience and BOOK_WORDS
    // parity, DAO parity.
    // khawateen/men/women and bare
    // kitaab stay out (owner).
    @Test
    fun audienceAndType() = runBlocking {
        for (word in listOf("bachcho")) {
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
            "bachchi", "bachchiyan",
            "bachchion", "bachiyaan",
            "larkion", "ladkion"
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
            listOf("bachchi", "bachcho")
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

        for (word in listOf(
            "shurooh", "shuroo", "کتب",
            "kitaabein", "kitabon",
            "e_book", "سوالنامہ"
        )) {
            assertTrue(word, isBookRequest(word))
        }
        assertEquals(
            "sharh", canonicalBookType("shurooh")
        )
        assertEquals(
            "sharh", canonicalBookType("shuroo")
        )
        assertEquals(
            "sharh", books().requestedType("shurooh")
        )
        assertEquals(
            "past_paper",
            canonicalBookType("سوالنامہ")
        )
        // Bare book words ask no hard
        // filter (owner decision).
        assertNull(books().requestedType("kitaab"))
    }

    // F11: ai inverse switches
    // (canonical guard), language
    // spellings, config keys.
    @Test
    fun languageForms() {
        for (word in listOf(
            "pukhtu", "pakhtu", "pushtoo"
        )) {
            assertEquals(
                word, "ps",
                LocalDataSync
                    .canonicalImportLanguage(word)
            )
        }
        for (key in listOf(
            "activeLocales",
            "active_locales",
            "active-locales",
            "localeOptions",
            "locale_options",
            "locale-options"
        )) {
            assertEquals(
                key, listOf("ur"),
                parseQaConfigData(
                    mapOf(key to listOf("urdu"))
                ).languages
            )
        }
        for (key in listOf(
            "geminiToggle", "isGeminiEnabled",
            "gemini_toggle",
            "is_gemini_enabled",
            "gemini-toggle",
            "is-gemini-enabled"
        )) {
            assertFalse(
                key,
                parseQaConfigData(
                    mapOf(key to false)
                ).aiEnabled
            )
        }
        for (key in listOf(
            "aiDisabled", "geminiDisabled",
            "aiOff", "geminiOff",
            "ai_disabled",
            "gemini_disabled", "ai_off",
            "gemini_off", "ai-disabled",
            "gemini-disabled", "ai-off",
            "gemini-off"
        )) {
            assertFalse(
                key,
                parseQaConfigData(
                    mapOf(key to true)
                ).aiEnabled
            )
            assertTrue(
                key,
                parseQaConfigData(
                    mapOf(key to false)
                ).aiEnabled
            )
        }
        // Canonical positive wins over
        // an inverse behind it; a
        // malformed inverse fails
        // closed.
        assertTrue(
            parseQaConfigData(
                mapOf(
                    "aiEnabled" to true,
                    "aiDisabled" to true
                )
            ).aiEnabled
        )
        assertFalse(
            parseQaConfigData(
                mapOf("aiDisabled" to "yes")
            ).aiEnabled
        )
    }

    // F12: hawala labels and
    // separators.
    @Test
    fun hawalaLabelsSeparators() {
        for (raw in listOf(
            "Suggested references: کتاب",
            "Recommended references: کتاب",
            "Additional reading: کتاب",
            "Selected reading: کتاب",
            "Cited references: کتاب",
            "List of sources: کتاب",
            "Sources cited: کتاب",
            "Bibliography list: کتاب",
            "Suggested references number: کتاب",
            "Bibliography list no: کتاب"
        )) {
            assertEquals(
                raw, "کتاب",
                LocalDataSync.boundedHawalaReference(raw)
            )
        }
        for (sep in listOf(
            "\u2035", "\u2036", "\u2037",
            "\u070A", "\u070B", "\u070C",
            "\u070D"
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
            "Suggested references book is here",
            "Bibliography list book is here",
            "Sources cited book is here"
        )) {
            assertEquals(
                raw, raw,
                LocalDataSync.boundedHawalaReference(raw)
            )
        }
    }

    // F13: volume range spellings
    // digit + ordinal + dedup;
    // fullwidth/small list
    // separators. ~ stays a range,
    // the ASCII comma stays unsafe.
    @Test
    fun volumeRangeSpellingsAndLists() {
        for (raw in listOf(
            "jild 3 lai-kr 5 tak",
            "jild 3 se-lai-kr 5 tak",
            "jild 3 lai ke 5 tak",
            "jild 3 se lai ke 5 tak",
            "jild 3 laikar 5 tak",
            "jild 3 laike 5 tak",
            "jild 3 laikr 5 tak",
            "jild 3 lai-ker 5 tak"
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
            "hissa awwal lai ke soum tak",
            "hissa awwal laikar soum tak",
            "hissa awwal laike soum tak",
            "hissa awwal laikr soum tak",
            "hissa awwal lai-kr soum tak",
            "hissa awwal lai-ker soum tak"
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
                "jild 3 laikar aaya"
            )
        )
        for (sep in listOf(
            "\uFF1C", "\uFF1E", "\uFF40",
            "\uFE64", "\uFE65", "\uFF01",
            "\uFF1F", "\uFF04", "\uFF05",
            "\u2021"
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
        assertEquals(
            setOf(3, 4, 5),
            combinedBookVolumeNumbers("jild 3~5")
        )
        assertTrue(
            combinedBookVolumeNumbers("jild 3,4")
                .isEmpty()
        )
    }

    // Khas: copy is the full invite
    // link, chip is Invite link CODE,
    // proven-published exact only;
    // clipboard recheck never
    // code-only.
    @Test
    fun khas_copyIsFullLinkProvenPublishedExactOnly() {
        assertEquals(
            "Invite link · ABC234",
            inviteLinkChipLabel("ABC234")
        )
        assertEquals(
            "https://gen-lang-client-0318050933" +
                ".firebaseapp.com/join/ABC234",
            extractCopyableInviteLink("ABC234")
        )
        assertEquals(
            "https://gen-lang-client-0318050933" +
                ".firebaseapp.com/join/ABC234",
            InviteLink.buildInviteLink("ABC234")
        )
        assertNull(extractCopyableInviteLink("abc234"))
        assertNull(extractCopyableInviteLink(" ABC234 "))
        assertNull(extractCopyableInviteLink("ABC-234"))
        assertNull(extractCopyableInviteLink(""))
        assertEquals(
            CopyInviteLinkOutcome.Ready,
            GroupRepository.copyInviteLinkDecision(
                exactCode = true,
                publishOwed = false,
                publishOutcome = ShareInviteOutcome.Published
            )
        )
        assertEquals(
            CopyInviteLinkOutcome.NotReady,
            GroupRepository.copyInviteLinkDecision(
                exactCode = true,
                publishOwed = true,
                publishOutcome = ShareInviteOutcome.Unpublished
            )
        )
        assertEquals(
            CopyInviteLinkOutcome.Ready,
            GroupRepository.copyClipboardRecheckDecision(
                membershipValid = true,
                currentCode = "ABC234",
                preparedCode = "ABC234"
            )
        )
        assertEquals(
            CopyInviteLinkOutcome.NotReady,
            GroupRepository.copyClipboardRecheckDecision(
                membershipValid = true,
                currentCode = "XYZ789",
                preparedCode = "ABC234"
            )
        )
        assertEquals(
            CopyInviteLinkOutcome.BlockedNotMember,
            GroupRepository.copyClipboardRecheckDecision(
                membershipValid = false,
                currentCode = "ABC234",
                preparedCode = "ABC234"
            )
        )
    }
}
