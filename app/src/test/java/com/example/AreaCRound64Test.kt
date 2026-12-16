package com.example

import android.content.Context
import androidx.compose.ui.text.LinkAnnotation
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementParser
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

// Round 64 Area C regression tests (written, not
// run here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound64Test {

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

    // F1: Tibetan brackets wrap a hawala,
    // stop linkify, validator rejects.
    @Test
    fun tibetanBracketParity() {
        for ((open, close) in listOf(
            "\u0F3A" to "\u0F3B",
            "\u0F3C" to "\u0F3D"
        )) {
            for (mark in listOf(open, close)) {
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
            }
            assertEquals(
                open, "کتاب",
                LocalDataSync.boundedHawalaReference(
                    "${open}حوالہ: کتاب${close}"
                )
            )
        }
        assertTrue(
            isValidHttpUrlWithHost(
                "https://example.com/a_(b)"
            )
        )
    }

    // F2: FCM fullwidth separators, delete
    // pulverise/atomise, sync forms/flags,
    // flag values, form keys. deactivate
    // untouched (owner).
    @Test
    fun fcmForms() {
        for (sep in listOf(
            "\uFF04", "\uFF05", "\uFF3E",
            "\uFF06", "\uFF0A", "\uFF0B",
            "\uFF1D", "\uFF20", "\uFF3B",
            "\uFF3D", "\uFF5B", "\uFF5D",
            "\uFF5E", "\uFF40"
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
            "pulverise" to "pulverised",
            "atomise" to "atomised"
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
            "get_data", "load_data", "data_pull",
            "fetch", "update", "download"
        )) {
            assertTrue(
                type,
                fcmSyncRequested(
                    mapOf("type" to type)
                )
            )
        }
        for (type in listOf(
            "get_data", "load_data", "data_pull"
        )) {
            assertTrue(
                type,
                fcmSyncRequested(
                    mapOf(type to "true")
                )
            )
        }
        for (value in listOf(
            "instantly", "right_now",
            "right now", "at_once", "at once"
        )) {
            assertTrue(
                value,
                fcmSyncRequested(
                    mapOf("sync" to value)
                )
            )
        }
        for (key in listOf(
            "job_type", "jobType",
            "event_kind", "eventKind",
            "message_kind", "messageKind",
            "action_name", "actionName",
            "command_name", "commandName"
        )) {
            assertEquals(
                key, "deleted",
                fcmRetractKind(
                    mapOf(key to "deleted")
                )
            )
            assertTrue(
                key,
                fcmSyncRequested(
                    mapOf(key to "sync_now")
                )
            )
        }
        assertFalse(
            fcmSyncRequested(
                mapOf("sync" to "maybe")
            )
        )
    }

    // F3: cap aliases and weekly twins,
    // once forms, urgent keys, targeting
    // keys; stored-copy and merge-delete
    // parity (all sites, snake/kebab).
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
            "quotaDaily", "quota_daily", "quota-daily",
            "dailyDisplayLimit", "daily_display_limit", "daily-display-limit",
            "maxImpressionsDaily", "max_impressions_daily", "max-impressions-daily"
        )) {
            assertEquals(
                key, 2,
                parse(mapOf(key to 2))?.maxShowsPerDay
            )
        }
        for (key in listOf(
            "quotaWeekly", "quota_weekly", "quota-weekly",
            "weeklyDisplayLimit", "weekly_display_limit", "weekly-display-limit",
            "maxImpressionsWeekly", "max_impressions_weekly", "max-impressions-weekly"
        )) {
            assertEquals(
                key, 9,
                parse(mapOf(key to 9))?.maxShowsPerWeek
            )
        }
        for (key in listOf(
            "oneTime", "one_time", "one-time",
            "singleTime", "single_time", "single-time",
            "showSingleTime", "show_single_time", "show-single-time",
            "displaySingle", "display_single", "display-single"
        )) {
            assertTrue(
                key,
                parse(mapOf(key to true))?.showOnce ==
                    true
            )
        }
        assertTrue(
            parse(mapOf("once" to true))?.showOnce ==
                true
        )
        for (key in listOf(
            "emergency", "isImportant", "is_important",
            "is-important", "importantFlag", "important_flag",
            "important-flag", "priorityEmergency", "priority_emergency",
            "priority-emergency"
        )) {
            assertTrue(
                key,
                parse(mapOf(key to true))?.isUrgent ==
                    true
            )
        }
        assertTrue(
            parse(mapOf("urgent" to true))?.isUrgent ==
                true
        )
        for (key in listOf(
            "absentForDays", "absent_for_days", "absent-for-days",
            "offlineForDays", "offline_for_days", "offline-for-days",
            "awayForDays", "away_for_days", "away-for-days",
            "dormantForDays", "dormant_for_days", "dormant-for-days",
            "daysSinceLastActive", "days_since_last_active", "days-since-last-active",
            "daysSinceLastVisit", "days_since_last_visit", "days-since-last-visit",
            "lastVisitDays", "last_visit_days", "last-visit-days"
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
                    "\"quotaDaily\":2," +
                    "\"weeklyDisplayLimit\":9," +
                    "\"isImportant\":true," +
                    "\"oneTime\":true," +
                    "\"absentForDays\":7}"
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
            "quotaDaily", "daily_display_limit",
            "max-impressions-weekly", "oneTime",
            "single_time", "emergency",
            "priority-emergency", "absentForDays",
            "last_visit_days"
        )) {
            assertTrue(key, map.containsKey(key))
        }
    }

    // F4: manifest aliases, twins,
    // first-present-wins (canonical
    // version guard).
    @Test
    fun manifestAliases() {
        val sha = "a".repeat(64)
        fun manifest(
            versionKey: String = "version",
            version: Int = 12,
            urlKey: String = "url",
            byteKey: String = "bytes",
            shaKey: String = "sha256",
            countsKey: String = "entries",
            extra: String = ""
        ) = LocalDataSync.parseManifest(
            "{\"$versionKey\":$version,\"files\":{" +
                "\"starter\":{" +
                "\"$urlKey\":" +
                "\"https://example.com/s.json\"," +
                "\"$byteKey\":100," +
                "\"$shaKey\":\"$sha\"," +
                "\"$countsKey\":{\"qa\":1," +
                "\"notes\":2,\"books\":3}" +
                extra + "}}}"
        )
        for (key in listOf(
            "download_url", "download-url", "fileLink",
            "file_link", "file-link", "sourceLink",
            "source_link", "source-link", "dataLink",
            "data_link", "data-link", "assetLink",
            "asset_link", "asset-link", "remoteLink",
            "remote_link", "remote-link", "cdnLink",
            "cdn_link", "cdn-link", "directLink",
            "direct_link", "direct-link", "fileUri",
            "file_uri", "file-uri", "sourceUri",
            "source_uri", "source-uri", "dataUri",
            "data_uri", "data-uri", "contentUri",
            "content_uri", "content-uri"
        )) {
            assertEquals(
                key, 100,
                manifest(urlKey = key)?.starter?.bytes
            )
        }
        for (key in listOf(
            "size_bytes", "size-bytes", "byte_count",
            "byte-count", "dataSize", "data_size",
            "data-size", "downloadLength", "download_length",
            "download-length", "bundleBytes", "bundle_bytes",
            "bundle-bytes", "packageBytes", "package_bytes",
            "package-bytes"
        )) {
            assertEquals(
                key, 100,
                manifest(byteKey = key)?.starter?.bytes
            )
        }
        for (key in listOf(
            "dataSha256", "data_sha256", "data-sha256",
            "bundleSha256", "bundle_sha256", "bundle-sha256",
            "packageSha256", "package_sha256", "package-sha256",
            "sha256Value", "sha256_value", "sha256-value",
            "fileChecksum", "file_checksum", "file-checksum",
            "contentChecksum", "content_checksum", "content-checksum",
            "dataChecksum", "data_checksum", "data-checksum"
        )) {
            assertEquals(
                key, sha,
                manifest(shaKey = key)?.starter?.sha256
            )
        }
        for (key in listOf(
            "entryTotals", "entry_totals",
            "entry-totals"
        )) {
            val parsed = manifest(countsKey = key)
            assertEquals(key, 1, parsed?.starter?.qaCount)
            assertEquals(
                key, 3, parsed?.starter?.booksCount
            )
        }
        for (key in listOf(
            "version-number", "datasetNumber", "dataset_number",
            "dataset-number", "bundleNumber", "bundle_number",
            "bundle-number", "contentNumber", "content_number",
            "content-number", "packageNumber", "package_number",
            "package-number", "versionCode", "version_code",
            "version-code"
        )) {
            assertEquals(
                key, 12,
                manifest(versionKey = key)?.version
            )
            // Per-file version alias too.
            val parsed = LocalDataSync.parseManifest(
                "{\"version\":9,\"files\":{" +
                    "\"starter\":{" +
                    "\"url\":" +
                    "\"https://example.com/s.json\"," +
                    "\"bytes\":100," +
                    "\"sha256\":\"$sha\"," +
                    "\"$key\":12," +
                    "\"entries\":{\"qa\":1," +
                    "\"notes\":2,\"books\":3}}}}"
            )
            assertEquals(
                key, 12, parsed?.starter?.version
            )
        }
        // First present wins: canonical
        // version guards a later alias, and
        // a bad first bytes rejects whole.
        assertEquals(
            12,
            LocalDataSync.parseManifest(
                "{\"version\":12," +
                    "\"versionCode\":99,\"files\":{" +
                    "\"starter\":{" +
                    "\"url\":" +
                    "\"https://example.com/s.json\"," +
                    "\"bytes\":100," +
                    "\"sha256\":\"$sha\"," +
                    "\"entries\":{\"qa\":1," +
                    "\"notes\":2,\"books\":3}}}}"
            )?.version
        )
        val badBytes = manifest(
            extra = ",\"dataSize\":200"
        )
        assertEquals(100, badBytes?.starter?.bytes)
        val rejected = LocalDataSync.parseManifest(
            "{\"version\":12,\"files\":{" +
                "\"starter\":{" +
                "\"url\":\"https://example.com/s.json\"," +
                "\"bytes\":0,\"dataSize\":100," +
                "\"sha256\":\"$sha\"," +
                "\"entries\":{\"qa\":1," +
                "\"notes\":2,\"books\":3}}}}"
        )
        assertNull(rejected?.starter)
        assertTrue(
            rejected?.rejectedKeys
                ?.contains("starter") == true
        )
    }

    // F5: bare active keys, bare inverse
    // keys, released/issued/posted/
    // accepted values, created aliases.
    @Test
    fun createdAtAndActiveFlag() {
        val seconds = 1_767_225_600L
        val millis = seconds * 1000L
        fun created(json: String): Long =
            LocalDataSync.parseCreatedAtMillis(
                JSONObject(json)
            )
        for (key in listOf(
            "edited-at", "creation-date",
            "created-date", "date-added"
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
            "timestamp_ms", "timestamp-ms",
            "time_ms", "time-ms",
            "created_millis", "created-millis"
        )) {
            assertEquals(
                key, millis,
                created("{\"$key\":$millis}")
            )
        }
        fun active(json: String): Boolean =
            LocalDataSync.parseActiveFlag(
                JSONObject(json)
            )
        for (key in listOf(
            "published", "approved", "live",
            "online", "available", "open",
            "public", "ready", "confirmed",
            "verified"
        )) {
            assertTrue(
                key, active("{\"$key\":true}")
            )
            assertFalse(
                key, active("{\"$key\":false}")
            )
        }
        for (key in listOf(
            "expired", "revoked", "suspended",
            "paused", "locked", "muted",
            "shelved", "parked", "retired",
            "deprecated", "stopped", "trashed",
            "frozen", "void"
        )) {
            assertFalse(
                key, active("{\"$key\":true}")
            )
            assertTrue(
                key, active("{\"$key\":false}")
            )
        }
        for (value in listOf(
            "released", "issued", "posted",
            "accepted"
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
            "expired", "revoked", "suspended",
            "frozen", "void"
        )) {
            assertFalse(
                value,
                active("{\"active\":\"$value\"}")
            )
        }
        assertTrue(active("{}"))
    }

    // F6: ai inverse switches (canonical
    // guard), pushtu, locale keys,
    // separators.
    @Test
    fun languageForms() {
        assertEquals(
            "ps",
            LocalDataSync
                .canonicalImportLanguage("pushtu")
        )
        for (key in listOf(
            "displayLocales", "display_locales", "display-locales",
            "interfaceLocales", "interface_locales", "interface-locales",
            "appLocales", "app_locales", "app-locales",
            "uiLocales", "ui_locales", "ui-locales",
            "visibleLocales", "visible_locales", "visible-locales",
            "pickerLocales", "picker_locales", "picker-locales"
        )) {
            assertEquals(
                key, listOf("ur"),
                parseQaConfigData(
                    mapOf(key to listOf("urdu"))
                ).languages
            )
        }
        for (sep in listOf(
            "\u2028", "\u2029", "\u3002",
            "\uFF01", "\uFF1F", "\uFF05",
            "\u2026"
        )) {
            assertEquals(
                sep, listOf("ur", "en"),
                parseQaConfigData(
                    mapOf(
                        "languages" to "ur${sep}en"
                    )
                ).languages
            )
        }
        for (key in listOf(
            "isAiDisabled", "is_ai_disabled", "is-ai-disabled",
            "isGeminiDisabled", "is_gemini_disabled", "is-gemini-disabled",
            "aiInactive", "ai_inactive", "ai-inactive",
            "geminiInactive", "gemini_inactive", "gemini-inactive",
            "noGemini", "no_gemini", "no-gemini"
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
        // disableAi / noAi already read;
        // canonical positive wins; a
        // malformed inverse fails closed.
        assertFalse(
            parseQaConfigData(
                mapOf("disableAi" to true)
            ).aiEnabled
        )
        assertFalse(
            parseQaConfigData(
                mapOf("noAi" to true)
            ).aiEnabled
        )
        assertTrue(
            parseQaConfigData(
                mapOf(
                    "aiEnabled" to true,
                    "isAiDisabled" to true
                )
            ).aiEnabled
        )
        assertFalse(
            parseQaConfigData(
                mapOf("isAiDisabled" to "yes")
            ).aiEnabled
        )
    }

    // F7: Gemini Go/Liquid/Scheme
    // comments, new keys, separators.
    // ASCII dot stays one value.
    @Test
    fun geminiCommentsKeysSeparators() {
        for (raw in listOf(
            "{{/* [\"shell\"] */}} [\"item_1\"]",
            "{% comment %}[\"shell\"]" +
                "{% endcomment %}[\"item_1\"]",
            "{%comment%}[\"shell\"]" +
                "{%endcomment%}[\"item_1\"]",
            "#;[\"shell\"] [\"item_1\"]",
            "#; {\"shell\":1} [\"item_1\"]",
            "#;\"shell\" [\"item_1\"]",
            "[\"item_1\" {{/*]*/}}]",
            "[\"item_1\" {% comment %}]" +
                "{% endcomment %}]"
        )) {
            assertEquals(
                raw, listOf("item_1"),
                GeminiBookSuggest.parseTitles(raw)
            )
        }
        // String content is never masked.
        for (raw in listOf(
            "a{{/*b", "a{% comment %}b", "a#;b"
        )) {
            assertEquals(
                raw, listOf(raw),
                GeminiBookSuggest.parseTitles(
                    "[\"$raw\"]"
                )
            )
        }
        for (key in listOf(
            "keyWords", "key_words", "key-words",
            "queryWords", "query_words", "query-words",
            "relevantKeywords", "relevant_keywords", "relevant-keywords",
            "termList", "term_list", "term-list",
            "keywordList", "keyword_list", "keyword-list"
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
            "topTitles", "top_titles", "top-titles",
            "finalTitles", "final_titles", "final-titles",
            "outputTitles", "output_titles", "output-titles",
            "matchedTitles", "matched_titles", "matched-titles",
            "resultTitles", "result_titles", "result-titles",
            "candidateIds", "candidate_ids", "candidate-ids",
            "candidateTitles", "candidate_titles", "candidate-titles",
            "foundTitles", "found_titles", "found-titles",
            "pickedTitles", "picked_titles", "picked-titles",
            "itemTitles", "item_titles", "item-titles",
            "bookNames", "book_names", "book-names"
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
            "\uFF08", "\uFF09", "\uFF3B",
            "\uFF3D", "\uFF5B", "\uFF5D",
            "\uFE59", "\uFE5A", "\uFE5B",
            "\uFE5C", "\uFE5D", "\uFE5E",
            "\u3008", "\u3009", "\u300A",
            "\u300B", "\u300C", "\u300D",
            "\u300E", "\u300F", "\u3010",
            "\u3011", "\u201C", "\u201D",
            "\u2018", "\u2019", "\u2020",
            "\u2021", "\u2030", "\u2031",
            "\u2032", "\u2033", "\u2034",
            "\u2035", "\u2036", "\u2037",
            "\u2043"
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

    // F8: darja Urdu + Roman spellings.
    @Test
    fun darjaForms() {
        for ((raw, expected) in listOf(
            "پہلا درجہ" to "عامہ اول",
            "پہلے درجہ" to "عامہ اول",
            "پہلی درجہ" to "عامہ اول",
            "دوسرا درجہ" to "عامہ دوم",
            "دوسرے درجہ" to "عامہ دوم",
            "دوسری درجہ" to "عامہ دوم",
            "doosre darja" to "عامہ دوم",
            "تیسرا درجہ" to "خاصہ اول",
            "تیسرے درجہ" to "خاصہ اول",
            "تیسری درجہ" to "خاصہ اول",
            "tisre darja" to "خاصہ اول",
            "paanchveen saal" to "عالیہ اول",
            "paanchveen darja" to "عالیہ اول",
            "chhatay darja" to "عالیہ دوم",
            "chhatvin darja" to "عالیہ دوم",
            "chhathvin darja" to "عالیہ دوم",
            "satwaan darja" to "عالمیہ اول",
            "satvin darja" to "عالمیہ اول"
        )) {
            assertEquals(
                raw, expected, books().parseDarja(raw)
            )
        }
        for (word in listOf(
            "doosre", "tisre", "chhatay",
            "chhatvin", "chhathvin", "satwaan",
            "satvin", "paanchveen"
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

    // F9: audience and BOOK_WORDS parity,
    // DAO parity. khawateen/men/women and
    // bare kitaab stay out (owner).
    @Test
    fun audienceAndType() = runBlocking {
        for (word in listOf("bacha", "bachchay")) {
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
            "bachi", "bachchiyaan", "banaatein"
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
            listOf("bachi", "bacha")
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
            "kitaabain", "kitaabcha", "risalaat",
            "رسالات", "hashiyaat", "sawaalnama"
        )) {
            assertTrue(word, isBookRequest(word))
        }
        assertEquals(
            "book", canonicalBookType("kitaabain")
        )
        assertEquals(
            "book", canonicalBookType("kitaabcha")
        )
        assertEquals(
            "book", canonicalBookType("risalaat")
        )
        assertEquals(
            "book", canonicalBookType("رسالات")
        )
        assertEquals(
            "sharh", canonicalBookType("hashiyaat")
        )
        assertEquals(
            "past_paper",
            canonicalBookType("sawaalnama")
        )
        // Bare book words ask no hard
        // filter (owner decision).
        assertNull(books().requestedType("kitaab"))
    }

    // F10: hawala labels and separators.
    @Test
    fun hawalaLabelsSeparators() {
        for (raw in listOf(
            "Works referenced: کتاب",
            "References cited: کتاب",
            "Cited sources: کتاب",
            "Source references: کتاب",
            "Reading list: کتاب",
            "Further sources: کتاب",
            "Selected sources: کتاب",
            "Additional sources: کتاب",
            "Recommended sources: کتاب",
            "Suggested sources: کتاب",
            "Bibliographic references: کتاب",
            "Works cited list: کتاب",
            "List of works cited: کتاب",
            "Reading list number: کتاب",
            "Further sources no: کتاب"
        )) {
            assertEquals(
                raw, "کتاب",
                LocalDataSync.boundedHawalaReference(raw)
            )
        }
        for (sep in listOf(
            "\u2038", "\u0700", "\u070F"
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
            "Reading list book is here",
            "Further sources book is here",
            "Works referenced book is here"
        )) {
            assertEquals(
                raw, raw,
                LocalDataSync.boundedHawalaReference(raw)
            )
        }
    }

    // F11: volume list fullwidth
    // separators, se-lai-ker/kar range,
    // mathematical e exponent parity.
    // ~ stays a range, the ASCII comma
    // stays unsafe, U+24E0 / U+1D4A are
    // not e (owner).
    @Test
    fun volumeRangeSpellingsAndLists() {
        for (raw in listOf(
            "jild 3 se-lai-ker 5 tak",
            "jild 3 se-lai-kar 5 tak",
            "jild 3 se lai ker 5 tak"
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
            "hissa awwal se lai ker soum tak",
            "hissa awwal se lai kar soum tak"
        )) {
            assertEquals(
                raw, setOf(1, 2, 3),
                ordinalPairBookVolumeNumbers(raw)
            )
        }
        for (sep in listOf(
            "\uFF0A", "\uFF03", "\uFF20",
            "\uFF1D", "\uFF3C", "\uFF3E",
            "\uFF3F"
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
        }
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
            "\uD835\uDC1E", "\uD835\uDC52", "\uD835\uDC86",
            "\uD835\uDCBA", "\uD835\uDCEE", "\uD835\uDD22",
            "\uD835\uDD56", "\uD835\uDD8A", "\uD835\uDDBE",
            "\uD835\uDDF2", "\uD835\uDE26", "\uD835\uDE5A",
            "\uD835\uDE8E"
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
        for (mark in listOf("\u24E0", "\u1D4A")) {
            assertNull(manifestInt("12${mark}0"))
            assertNull(
                mark,
                boundedBookVolumeNumber(
                    "جلد 2${mark}0"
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
