package com.example

import com.example.badges.MilestoneBadgeManager
import com.example.data.BackupCodec
import com.example.data.GlobalStatsCache
import com.example.data.local.DailyCountEntity
import com.example.groups.GroupLogic
import com.example.qa.parseAiEnabled
import com.example.qa.parseConfigLanguages
import com.example.ui.MainUiState
import com.example.ui.screens.HistoryListItem
import com.example.ui.screens.buildHistoryListItems
import com.example.ui.screens.extractCopyableInviteLink
import com.example.ui.screens.groupHistoryDays
import com.example.ui.screens.inviteLinkChipLabel
import com.example.ui.screens.normalizeYearsInputOrNull
import com.example.update.DriveVersionJsonUpdateSource
import com.google.firebase.Timestamp
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.YearMonth
import java.util.Date
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 64 Area A regression tests (written, not
// run here — Gradle is blocked in this cell).
// Triage C: org.json / SettingsScreen clinit need Android shadows.
@RunWith(RobolectricTestRunner::class)
class AreaARound64Test {

    // F1: global total / user / updated /
    // milestone singular aliases.
    @Test
    fun globalAliases() {
        val fetchedAt = 1_767_225_600_000L
        for (key in listOf(
            "grandTotal", "grand_total",
            "grand-total", "globalTotal",
            "global_total", "global-total",
            "totalDurood", "total_durood",
            "total-durood", "duroodCount",
            "durood_count", "durood-count"
        )) {
            val parsed = GlobalStatsCache
                .parseGlobalStatsDocument(
                    true,
                    mapOf(key to 123L, "userCount" to 3L),
                    fetchedAt
                )
            assertEquals(key, 123L, parsed?.totalCount)
        }
        for (key in listOf(
            "usersCount", "users_count",
            "users-count", "totalUserCount",
            "total_user_count",
            "total-user-count", "memberCount",
            "member_count", "member-count"
        )) {
            val parsed = GlobalStatsCache
                .parseGlobalStatsDocument(
                    true,
                    mapOf("totalCount" to 10L, key to 42L),
                    fetchedAt
                )
            assertEquals(key, 42L, parsed?.userCount)
        }
        // updatedAt as Timestamp / Date /
        // millis; lastUpdatedAt / updated.
        for (value in listOf<Any>(
            Timestamp(Date(fetchedAt)),
            Date(fetchedAt), fetchedAt,
            fetchedAt.toString()
        )) {
            val parsed = GlobalStatsCache
                .parseGlobalStatsDocument(
                    true,
                    mapOf(
                        "totalCount" to 10L,
                        "userCount" to 3L,
                        "updatedAt" to value
                    ),
                    fetchedAt
                )
            assertEquals(
                value.toString(), fetchedAt,
                parsed?.serverUpdatedAtMillis
            )
        }
        for (key in listOf(
            "lastUpdatedAt", "last_updated_at",
            "last-updated-at", "updated"
        )) {
            val parsed = GlobalStatsCache
                .parseGlobalStatsDocument(
                    true,
                    mapOf(
                        "totalCount" to 10L,
                        "userCount" to 3L,
                        key to fetchedAt
                    ),
                    fetchedAt
                )
            assertEquals(
                key, fetchedAt,
                parsed?.serverUpdatedAtMillis
            )
        }
        // Ancient updatedAt does not shadow
        // a good lastUpdatedAt; canonical
        // still wins when bounded-valid.
        val shadow = GlobalStatsCache
            .parseGlobalStatsDocument(
                true,
                mapOf(
                    "totalCount" to 10L,
                    "userCount" to 3L,
                    "updatedAt" to 1L,
                    "lastUpdatedAt" to fetchedAt,
                    "sentMilestone" to listOf(50_000L)
                ),
                fetchedAt
            )
        assertEquals(
            fetchedAt, shadow?.serverUpdatedAtMillis
        )
        assertEquals(
            listOf(50_000L), shadow?.sentMilestones
        )
        val announced = GlobalStatsCache
            .parseGlobalStatsDocument(
                true,
                mapOf(
                    "totalCount" to 10L,
                    "userCount" to 3L,
                    "announcedMilestone" to
                        mapOf("100000" to true)
                ),
                fetchedAt
            )
        assertEquals(
            listOf(100_000L), announced?.sentMilestones
        )
        val canonical = GlobalStatsCache
            .parseGlobalStatsDocument(
                true,
                mapOf(
                    "totalCount" to 10L,
                    "grandTotal" to 99L,
                    "userCount" to 3L,
                    "memberCount" to 99L,
                    "updatedAtMillis" to fetchedAt,
                    "updatedAt" to fetchedAt - 1_000L
                ),
                fetchedAt
            )
        assertEquals(10L, canonical?.totalCount)
        assertEquals(3L, canonical?.userCount)
        assertEquals(
            fetchedAt, canonical?.serverUpdatedAtMillis
        )
    }

    // F2: milestone not-sent words.
    @Test
    fun milestoneFalseWords() {
        for (falseForm in listOf(
            "not yet delivered",
            "not_yet_delivered",
            "not-yet-delivered", "yet to send",
            "yet_to_send", "yet-to-send",
            "to be sent", "to_be_sent",
            "to-be-sent", "awaiting delivery",
            "awaiting_delivery",
            "awaiting-delivery",
            "pending delivery",
            "pending_delivery",
            "pending-delivery", "in queue",
            "in_queue", "in-queue",
            "deactivated", "offline",
            "unavailable", "skipped",
            "dropped", "lost", "stale",
            "invalid", "error", "unknown",
            "coming soon", "coming_soon",
            "coming-soon"
        )) {
            assertTrue(
                falseForm,
                GlobalStatsCache
                    .isExplicitFalseMilestoneValue(
                        falseForm
                    )
            )
        }
        for (sentForm in listOf(
            "true", "sent", "delivered",
            "delivery", "queue", "known",
            "valid", "available", "online",
            "1", "1767225600000"
        )) {
            assertFalse(
                sentForm,
                GlobalStatsCache
                    .isExplicitFalseMilestoneValue(
                        sentForm
                    )
            )
        }
    }

    // F3: QaConfig inverse + positive keys.
    @Test
    fun qaConfigAiKeys() {
        for (key in listOf(
            "disableAi", "disable_ai",
            "disable-ai", "disableGemini",
            "disable_gemini", "disable-gemini",
            "aiBlocked", "ai_blocked",
            "ai-blocked", "geminiBlocked",
            "gemini_blocked", "gemini-blocked",
            "aiHidden", "ai_hidden",
            "ai-hidden", "hideAi", "hide_ai",
            "hide-ai", "noAi", "no_ai",
            "no-ai", "aiSuspended",
            "ai_suspended", "ai-suspended",
            "aiPaused", "ai_paused",
            "ai-paused", "aiStopped",
            "ai_stopped", "ai-stopped"
        )) {
            assertFalse(
                key, parseAiEnabled(mapOf(key to true))
            )
            assertTrue(
                key, parseAiEnabled(mapOf(key to false))
            )
            // Malformed fails closed.
            assertFalse(
                key, parseAiEnabled(mapOf(key to "yes"))
            )
        }
        for (key in listOf(
            "aiFeature", "ai_feature",
            "ai-feature", "aiMode", "ai_mode",
            "ai-mode", "aiStatus", "ai_status",
            "ai-status", "showAi", "show_ai",
            "show-ai", "askAi", "ask_ai",
            "ask-ai", "aiAsk", "ai_ask",
            "ai-ask"
        )) {
            assertFalse(
                key, parseAiEnabled(mapOf(key to false))
            )
            assertTrue(
                key, parseAiEnabled(mapOf(key to true))
            )
            assertFalse(
                key, parseAiEnabled(mapOf(key to "false"))
            )
        }
        // Canonical positive still wins
        // over an inverse beside it.
        assertTrue(
            parseAiEnabled(
                mapOf(
                    "aiEnabled" to true,
                    "disableAi" to true
                )
            )
        )
        assertFalse(
            parseAiEnabled(
                mapOf(
                    "aiEnabled" to false,
                    "disableAi" to false
                )
            )
        )
    }

    // F4: language keys + separators.
    @Test
    fun qaConfigLanguages() {
        for (key in listOf(
            "shownLanguages", "shown_languages",
            "shown-languages", "offeredLanguages",
            "offered_languages",
            "offered-languages",
            "languageChoices",
            "language_choices",
            "language-choices", "localeList",
            "locale_list", "locale-list",
            "enabledLocale", "enabled_locale",
            "enabled-locale"
        )) {
            assertEquals(
                key, listOf("ur", "en"),
                parseConfigLanguages(
                    mapOf(key to listOf("ur", "en"))
                )
            )
        }
        for (sep in listOf(
            "\u2023", "\u2043", "\u0387",
            "\u2024", "\uFE52", "\uFF07",
            "\u201C", "\u201D", "\u02D0",
            "\u00A6", "\u2016"
        )) {
            assertEquals(
                sep, listOf("ur", "en"),
                parseConfigLanguages(
                    mapOf("languages" to "ur${sep}en")
                )
            )
        }
        // Guards: bare shown/offered/choices
        // ignored, roman-urdu one language.
        for (key in listOf("shown", "offered", "choices")) {
            assertEquals(
                key, listOf("ur", "en", "ar"),
                parseConfigLanguages(mapOf(key to true))
            )
        }
        assertEquals(
            listOf("ur"),
            parseConfigLanguages(
                mapOf("languages" to "roman-urdu")
            )
        )
    }

    // F5+F6: update aliases / values /
    // fingerprint separators.
    @Test
    fun updateAliasesAndFingerprint() {
        val hex = "ab".repeat(32)
        fun parse(extra: String) =
            DriveVersionJsonUpdateSource
                .parseVersionJson(
                    "{\"versionCode\":200," +
                        "\"versionName\":\"2.0\"," +
                        "\"apkUrl\":" +
                        "\"https://example.com/a.apk\"" +
                        extra + "}"
                )
        for (key in listOf(
            "buildCode", "build_code",
            "build-code", "appVersionCode",
            "app_version_code",
            "app-version-code", "releaseCode",
            "release_code", "release-code"
        )) {
            val parsed = DriveVersionJsonUpdateSource
                .parseVersionJson(
                    "{\"$key\":201," +
                        "\"versionName\":\"2.1\"," +
                        "\"apkUrl\":" +
                        "\"https://example.com/b.apk\"}"
                )
            assertEquals(key, 201, parsed?.versionCode)
        }
        for (key in listOf(
            "appVersion", "app_version",
            "app-version", "releaseName",
            "release_name", "release-name"
        )) {
            val parsed = DriveVersionJsonUpdateSource
                .parseVersionJson(
                    "{\"versionCode\":201," +
                        "\"$key\":\"2.1\"," +
                        "\"apkUrl\":" +
                        "\"https://example.com/b.apk\"}"
                )
            assertEquals(key, "2.1", parsed?.versionName)
        }
        for (key in listOf(
            "apkLink", "apk_link", "apk-link",
            "downloadLink", "download_link",
            "download-link", "fileUrl",
            "file_url", "file-url",
            "releaseUrl", "release_url",
            "release-url", "updateUrl",
            "update_url", "update-url"
        )) {
            val parsed = DriveVersionJsonUpdateSource
                .parseVersionJson(
                    "{\"versionCode\":201," +
                        "\"versionName\":\"2.1\"," +
                        "\"$key\":" +
                        "\"https://example.com/b.apk\"}"
                )
            assertEquals(
                key, "https://example.com/b.apk",
                parsed?.downloadUrl
            )
        }
        for (key in listOf(
            "updateNotes", "update_notes",
            "update-notes", "changes",
            "description"
        )) {
            assertEquals(
                key, "Notes here",
                parse(",\"$key\":\"Notes here\"")
                    ?.changelog
            )
        }
        for (key in listOf(
            "mustUpdate", "must_update",
            "must-update", "updateRequired",
            "update_required",
            "update-required", "isRequired",
            "is_required", "is-required",
            "compulsory"
        )) {
            assertEquals(
                key, true,
                parse(",\"$key\":true")?.isForced
            )
        }
        for (value in listOf(
            "\"required\"", "\"must\"", "\"y\"",
            "\"on\"", "\"enabled\"", "\"force\"",
            "\"urgent\""
        )) {
            assertEquals(
                value, true,
                parse(",\"isForced\":$value")?.isForced
            )
        }
        for (value in listOf("\"n\"", "\"off\"", "\"optional\"")) {
            assertEquals(
                value, false,
                parse(",\"isForced\":$value")?.isForced
            )
        }
        for (key in listOf(
            "sha", "checksum", "hash",
            "apkHash", "apk_hash", "apk-hash",
            "digest", "fileSha256",
            "file_sha256", "file-sha256",
            "file_sha_256", "file-sha-256"
        )) {
            assertEquals(
                key, hex,
                parse(",\"$key\":\"$hex\"")?.sha256
            )
        }
        for (key in listOf(
            "size", "fileSize", "file_size",
            "file-size", "downloadSize",
            "download_size", "download-size",
            "contentLength", "content_length",
            "content-length"
        )) {
            assertEquals(
                key, 123_456L,
                parse(",\"$key\":123456")?.sizeBytes
            )
        }
        // Fingerprint pair separators.
        val pairs = List(32) { "ab" }
        for (sep in listOf(
            "/", "|", ";", ",", "\u00B7",
            "\u2013", "\uFF1A", "\u3000"
        )) {
            assertEquals(
                sep, hex,
                parse(
                    ",\"fingerprint\":\"" +
                        pairs.joinToString(sep) + "\""
                )?.sha256
            )
        }
        // 8-group separators.
        val groups = List(8) { "abababab" }
        for (sep in listOf(
            "/", "|", ";", ",", "\u00B7",
            "\u2013", "\uFF1A", "\u3000"
        )) {
            assertEquals(
                sep, hex,
                parse(
                    ",\"fingerprint\":\"" +
                        groups.joinToString(sep) + "\""
                )?.sha256
            )
        }
        // Guard: malformed shape drops.
        assertNull(
            parse(",\"sha256\":\"ab/cd|ef\"")?.sha256
        )
    }

    // F7: backup padding + grouping.
    @Test
    fun backupPaddingAndGrouping() {
        for (pad in listOf(
            "\u2007", "\u200B", "\u0301",
            "\uDB40\uDC61"
        )) {
            assertEquals(
                pad, "2026-12-01",
                BackupCodec.boundedTrimmedSpan(
                    "${pad}2026-12-01$pad", 10
                )
            )
            assertEquals(
                pad, "abc-1",
                BackupCodec.boundedTrimmedSpan(
                    "${pad}abc-1$pad", 128
                )
            )
        }
        // Trailing airaab on a real base
        // is NOT padding and rides whole.
        val airaab =
            "\u0645\u064F\u062D\u064E\u0645\u064E\u0651\u062F\u064C"
        assertEquals(
            airaab,
            BackupCodec.boundedTrimmedSpan(airaab, 32)
        )
        assertEquals(
            airaab,
            BackupCodec.boundedTrimmedSpan(
                "\u2007$airaab\u2007", 32
            )
        )
        // Decode: padded app tag / date /
        // counter id restore.
        val decoded = BackupCodec.decode(
            "{\"app\":\"\u20071 Crore\u2007\"," +
                "\"dailyCounts\":[{\"dateKey\":" +
                "\"\u200B2026-12-01\u200B\"," +
                "\"count\":5}]," +
                "\"customCounters\":[{\"id\":" +
                "\"\u0301c1\",\"name\":\"Sub\"," +
                "\"targetCount\":10," +
                "\"currentCount\":3}]}"
        )
        assertEquals(
            listOf("2026-12-01" to 5L), decoded.days
        )
        assertEquals(
            "c1", decoded.customCounters.single().id
        )
        fun bounded(raw: String) =
            BackupCodec.boundedLong(
                JSONObject().put("count", raw),
                "count", 0L..100_000_000L
            )
        for (sep in listOf(
            ".", "\u00B7", "\u2022", "\u2033",
            "\u2017", "\uFE4D"
        )) {
            assertEquals(
                sep, 1_000L, bounded("1${sep}000")
            )
            assertEquals(
                sep, "1000",
                GroupLogic.integerInputOrNull(
                    "1${sep}000", 12
                )
            )
            // Decimal-shape guard.
            assertNull(sep, bounded("1${sep}5"))
        }
    }

    // F8: verify null sections fail.
    @Test
    fun verifyNullSections() {
        for (key in listOf(
            "profile", "customCounters",
            "groups", "groupDailyLedger",
            "app", "version", "dailyCounts"
        )) {
            assertTrue(
                key,
                BackupCodec.verifyBackupRoundTrip(
                    "{\"dailyCounts\":[]," +
                        "\"$key\":null}"
                ).isFailure
            )
            assertTrue(
                key,
                BackupCodec.verifyBackupRoundTrip(
                    "{\"$key\":null}"
                ).isFailure
            )
        }
        // Guards: legit / empty-array pass.
        assertTrue(
            BackupCodec.verifyBackupRoundTrip(
                "{\"app\":\"1 Crore\"," +
                    "\"version\":1," +
                    "\"dailyCounts\":[]}"
            ).isSuccess
        )
    }

    // F9: years refuse + decimal twins.
    @Test
    fun yearsRefuseAndDecimal() {
        for (bad in listOf(
            "(1.5)", "[1.5]", "{1.5}",
            "\uFF081.5\uFF09", "\"1.5\"",
            "\u201C1.5\u201D", "\u20181.5",
            "1_5", "1\uFF3F5", "1~2",
            "1\uFF5E2", "$5", "1@2", "1#2",
            "1?2", "1!2", "1=2", "50\u00B0",
            "1\u20222", "1\u20262", "1\u20132",
            "1\u20142", "1\uFE582",
            "1\uFE632", "\u00AB1.5\u00BB",
            "\u20391.5\u203A", "1\u21922",
            "1\u21902", "1\u21D22"
        )) {
            assertNull(bad, normalizeYearsInputOrNull(bad))
        }
        for (sep in listOf(
            "\uFE52", "\u0387", "\u1803",
            "\u2025", "\uFE50"
        )) {
            assertEquals(
                sep, "1.5",
                normalizeYearsInputOrNull("1${sep}5")
            )
        }
        // Guards unchanged.
        assertEquals(
            "1.5", normalizeYearsInputOrNull("1,5")
        )
        assertEquals("", normalizeYearsInputOrNull(""))
    }

    // F10: badge separators / colons.
    @Test
    fun badgeSeparatorsColons() {
        val now = 1_767_225_600_000L
        for (sep in listOf(
            "/", "_", "-", ".", "\t",
            "\u2192", "\u2190", "\u2194",
            "\u21D2", "\u2024", "\uFE52",
            "\u3002", "\u06D4"
        )) {
            assertEquals(
                sep, mapOf(1 to now, 2 to now),
                MilestoneBadgeManager.parseTimestamps(
                    "1:$now${sep}2:$now",
                    nowMillis = now
                )
            )
        }
        for (colon in listOf(
            "\u02D1", "\u205A", "\u16EC",
            "\u0703"
        )) {
            assertEquals(
                colon, mapOf(1 to now, 2 to now),
                MilestoneBadgeManager.parseTimestamps(
                    "1${colon}$now;2${colon}$now",
                    nowMillis = now
                )
            )
        }
        // Guards: grouped dot/underscore
        // millis preserved, decimal rejects.
        assertEquals(
            mapOf(1 to now),
            MilestoneBadgeManager.parseTimestamps(
                "1:1.767.225.600.000",
                nowMillis = now
            )
        )
        assertEquals(
            mapOf(1 to now),
            MilestoneBadgeManager.parseTimestamps(
                "1:1_767_225_600_000",
                nowMillis = now
            )
        )
        assertEquals(
            emptyMap<Int, Long>(),
            MilestoneBadgeManager.parseTimestamps(
                "1:1.5", nowMillis = now
            )
        )
    }

    // F11: name next-base airaab.
    @Test
    fun nameNextBaseAiraab() {
        // Invisible, then orphan airaab,
        // then the next base: the word
        // boundary lands.
        assertEquals(
            "Ali \u064BRza",
            stripInvisibleNameChars(
                "Ali\u034F\u064BRza"
            )
        )
        assertEquals(
            "Ali \u064BRza",
            stripInvisibleNameChars(
                "Ali\uDB40\uDC61\u064BRza"
            )
        )
        // Double boundary invisible with
        // airaab before the next base.
        assertEquals(
            "Ali \u064BRza",
            stripInvisibleNameChars(
                "Ali\u034F\uFE0F\u064BRza"
            )
        )
        // Guards: airaab on its base rides
        // verbatim; edge invisible with
        // only marks after strips plain.
        val airaab =
            "\u0645\u064F\u062D\u064E\u0645\u064E\u0651\u062F"
        assertEquals(
            airaab, boundedCleanedNameOrNull(airaab)
        )
        assertEquals(
            "Ali",
            stripInvisibleNameChars("Ali\u034F\u064B")
        )
    }

    // F12: stats duplicate dateKey +
    // counter clamp.
    @Test
    fun statsDuplicateClamp() {
        val today = LocalDate.of(2026, 12, 16)
        val state = MainUiState(
            currentDate = today,
            allDays = listOf(
                DailyCountEntity(
                    "u1", "2026-12-10", 100L,
                    updatedAtMillis = 1_000L
                ),
                // Duplicate dateKey: highest
                // clamped count wins, once.
                DailyCountEntity(
                    "u1", "2026-12-10",
                    Long.MAX_VALUE,
                    updatedAtMillis = 2_000L
                ),
                DailyCountEntity(
                    "u1", "2026-12-10", 50L,
                    updatedAtMillis = 3_000L
                ),
                DailyCountEntity(
                    "u1", "2026-12-16", 100L
                )
            )
        )
        assertEquals(2, state.activeDaysCount)
        assertEquals("2026-12-10", state.bestDay?.dateKey)
        // (100,000,000 + 100 + 1) / 2.
        assertEquals(50_000_050L, state.averagePerActiveDay)
        // All-clamped average never wraps.
        val clamped = MainUiState(
            currentDate = today,
            allDays = (1..10).map { day ->
                DailyCountEntity(
                    "u1",
                    "2026-12-%02d".format(day),
                    Long.MAX_VALUE
                )
            }
        )
        assertEquals(10, clamped.activeDaysCount)
        assertEquals(
            100_000_000L, clamped.averagePerActiveDay
        )
    }

    // F13: history duplicate dedup +
    // caller-date grouping window.
    @Test
    fun historyDuplicateAndCallerDate() {
        val today = LocalDate.of(2026, 12, 16)
        val days = listOf(
            DailyCountEntity(
                "u1", "2026-12-10", 100L,
                updatedAtMillis = 1_000L
            ),
            DailyCountEntity(
                "u1", "2026-12-10", 300L,
                updatedAtMillis = 2_000L
            ),
            DailyCountEntity(
                "u1", "2026-12-10", 200L,
                updatedAtMillis = 3_000L
            ),
            DailyCountEntity("u1", "2026-12-16", 5L)
        )
        val (months, ungrouped) =
            groupHistoryDays(days, today)
        assertTrue(ungrouped.isEmpty())
        assertEquals(
            2, months[YearMonth.of(2026, 12)]?.size
        )
        val items = buildHistoryListItems(
            monthsMap = months,
            ungroupedDays = ungrouped,
            expandedYears = emptySet(),
            expandedMonths =
                setOf(YearMonth.of(2026, 12)),
            expandedWeeks = emptySet(),
            currentYear = 2026
        )
        val monthHeader = items
            .filterIsInstance<HistoryListItem.MonthHeader>()
            .single()
        assertEquals(305L, monthHeader.total)
        assertEquals(2, monthHeader.dayCount)
        // Raw duplicate map handed straight
        // to the builder dedups too.
        val rawItems = buildHistoryListItems(
            monthsMap = mapOf(
                YearMonth.of(2026, 12) to days
            ),
            ungroupedDays = days,
            expandedYears = emptySet(),
            expandedMonths = emptySet(),
            expandedWeeks = emptySet(),
            currentYear = 2026
        )
        val rawHeader = rawItems
            .filterIsInstance<HistoryListItem.MonthHeader>()
            .single()
        assertEquals(305L, rawHeader.total)
        assertEquals(2, rawHeader.dayCount)
        assertEquals(
            2,
            rawItems.filterIsInstance<HistoryListItem.Day>()
                .size
        )
        // Caller date judges the window:
        // a 2026 day is future/ungrouped
        // against a 2025 caller date.
        val (pastMonths, pastUngrouped) =
            groupHistoryDays(
                days, LocalDate.of(2025, 12, 16)
            )
        assertTrue(pastMonths.isEmpty())
        assertEquals(2, pastUngrouped.size)
    }

    // Khas: copy copies the FULL invite
    // link, chip says Invite link CODE.
    @Test
    fun khasInviteLinkCopyChip() {
        assertEquals(
            "Invite link \u00B7 ABC234",
            inviteLinkChipLabel("ABC234")
        )
        val link = extractCopyableInviteLink("ABC234")
        assertTrue(link != null)
        assertTrue(link!!.endsWith("/join/ABC234"))
        assertFalse(link == "ABC234")
        assertNull(extractCopyableInviteLink("abc234"))
    }
}
