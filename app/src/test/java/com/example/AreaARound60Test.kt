package com.example

import com.example.badges.MilestoneBadgeManager
import com.example.data.BackupCodec
import com.example.data.DuroodRepository
import com.example.data.GlobalStatsCache
import com.example.groups.GroupLogic
import com.example.qa.parseAiEnabled
import com.example.qa.parseConfigLanguages
import com.example.ui.components.announcementDayCountInput
import com.example.ui.components.isPlausibleSyncMillis
import com.example.ui.plausibleDisplayMillis
import com.example.ui.screens.normalizeYearsInput
import com.example.update.DriveVersionJsonUpdateSource
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 60 Area A regression tests (written, not
// run here — Gradle is blocked in this cell).
// Triage C: org.json / SettingsScreen clinit need Android shadows.
@RunWith(RobolectricTestRunner::class)
class AreaARound60Test {

    // F1: 2100 ceiling on every plausible bound;
    // legit now unchanged.
    @Test
    fun ceilingSiblings() {
        val ceiling = 4_102_444_800_000L
        val now = 1_767_225_600_000L
        assertEquals(
            ceiling,
            BackupCodec.maxAllowedMillis(Long.MAX_VALUE)
        )
        assertFalse(
            BackupCodec.isAllowedMillis(
                Long.MAX_VALUE, Long.MAX_VALUE
            )
        )
        assertNull(
            plausibleDisplayMillis(
                Long.MAX_VALUE, Long.MAX_VALUE
            )
        )
        assertFalse(
            isPlausibleSyncMillis(
                Long.MAX_VALUE, Long.MAX_VALUE
            )
        )
        assertFalse(
            GlobalStatsCache.isPlausibleFetchedAt(
                Long.MAX_VALUE, Long.MAX_VALUE
            )
        )
        assertTrue(
            GlobalStatsCache.isFutureFetchedAt(
                Long.MAX_VALUE, Long.MAX_VALUE
            )
        )
        assertEquals(
            0L,
            GlobalStatsCache
                .boundedServerUpdatedAtMillis(
                    Long.MAX_VALUE, Long.MAX_VALUE
                )
        )
        // Guards: legit now passes everywhere.
        assertTrue(BackupCodec.isAllowedMillis(now, now))
        assertEquals(now, plausibleDisplayMillis(now, now))
        assertTrue(isPlausibleSyncMillis(now, now))
        assertTrue(
            GlobalStatsCache.isPlausibleFetchedAt(now, now)
        )
        assertEquals(
            now,
            GlobalStatsCache
                .boundedServerUpdatedAtMillis(now, now)
        )
    }

    // F2: ai aliases OFF honoured; language
    // separators + keys; guards unchanged.
    @Test
    fun qaConfigAiAndLanguages() {
        for (key in listOf(
            "enableAI", "aiEnable", "ai_on", "gemini"
        )) {
            assertFalse(key, parseAiEnabled(mapOf(key to false)))
            assertTrue(key, parseAiEnabled(mapOf(key to true)))
            assertFalse(key, parseAiEnabled(mapOf(key to "false")))
        }
        // Canonical guard still wins.
        assertTrue(
            parseAiEnabled(
                mapOf(
                    "aiEnabled" to true,
                    "gemini" to false
                )
            )
        )
        for (sep in listOf(
            "^", "\$", "%", "!", "?", "'", "\"",
            "(", ")", "[", "]", "{", "}", "<",
            ">", "`", "\u200D", "\uFEFF", "\u00AD"
        )) {
            assertEquals(
                sep,
                listOf("ur", "en"),
                parseConfigLanguages(
                    mapOf("languages" to "ur${sep}en")
                )
            )
            assertEquals(
                sep,
                listOf("ur", "en"),
                parseConfigLanguages(
                    mapOf(
                        "languages" to
                            listOf("ur${sep}en")
                    )
                )
            )
        }
        for (key in listOf(
            "supportedLangs", "available_langs",
            "enabledLanguages", "languageList"
        )) {
            assertEquals(
                key,
                listOf("ur", "en"),
                parseConfigLanguages(
                    mapOf(key to listOf("ur", "en"))
                )
            )
            assertEquals(
                key,
                listOf("ur"),
                parseConfigLanguages(
                    mapOf(key to "urdu")
                )
            )
        }
        // Guards: roman-urdu one language,
        // English (US) reads en.
        assertEquals(
            listOf("ur"),
            parseConfigLanguages(
                mapOf("languages" to "roman-urdu")
            )
        )
        assertEquals(
            listOf("en"),
            parseConfigLanguages(
                mapOf(
                    "languages" to
                        listOf("English (US)")
                )
            )
        )
    }

    // F3: internal Cf, Turkish locale, status
    // words; sent forms stay sent.
    @Test
    fun milestoneFalseInternalCfAndStatus() {
        for (falseForm in listOf(
            "fal\u200Bse", "can\u200Dcelled",
            "cancelled", "canceled", "deleted",
            "removed", "failed", "queued",
            "draft", "paused", "blocked",
            "rejected", "archived", "never sent",
            "un-sent"
        )) {
            assertTrue(
                falseForm,
                GlobalStatsCache
                    .isExplicitFalseMilestoneValue(
                        falseForm
                    )
            )
        }
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale("tr", "TR"))
            // Turkish lowercase would fold the I
            // to a dotless form matching nothing.
            assertTrue(
                GlobalStatsCache
                    .isExplicitFalseMilestoneValue(
                        "DISABLED"
                    )
            )
            assertTrue(
                GlobalStatsCache
                    .isExplicitFalseMilestoneValue(
                        "INACTIVE"
                    )
            )
        } finally {
            Locale.setDefault(previous)
        }
        for (sentForm in listOf(
            "true", "sent", "on", "1",
            "1767225600000"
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

    // F4: sign/decimal paste refuses whole on
    // the shared integer judge; grouping and
    // Nd digits read plain.
    @Test
    fun integerFieldPasteGuard() {
        for (bad in listOf(
            "-100", "+100", "1.5", "1,5.5",
            "1e5", "100d", "- 100",
            "\u2212100", "1\u066B5", "abc100"
        )) {
            assertNull(
                bad,
                GroupLogic.integerInputOrNull(bad, 12)
            )
        }
        assertEquals(
            "100",
            GroupLogic.integerInputOrNull("100", 12)
        )
        assertEquals(
            "",
            GroupLogic.integerInputOrNull("", 12)
        )
        for (grouped in listOf(
            "1,000", "1'000", "1 000",
            "1\u00A0000", "1_000", "1\uFF0C000"
        )) {
            assertEquals(
                grouped,
                "1000",
                GroupLogic.integerInputOrNull(
                    grouped, 12
                )
            )
        }
        assertEquals(
            "123",
            GroupLogic.integerInputOrNull(
                "\u06F1\u06F2\u06F3", 12
            )
        )
        // Group-field over-max refuses whole.
        assertNull(
            GroupLogic.integerInputOrNull(
                "12345678", 7, refuseOverMax = true
            )
        )
        // Day-count twin.
        assertNull(announcementDayCountInput("-30"))
        assertNull(announcementDayCountInput("1.5"))
        assertEquals(
            "30", announcementDayCountInput("30")
        )
    }

    // F5: malformed grouping rejects in every
    // judge; legit separators read; global
    // Java-literal forms reject, 1e5 guard.
    @Test
    fun groupingJudges() {
        val fetchedAt = 1_767_225_600_000L
        fun bounded(raw: String) = BackupCodec.boundedLong(
            JSONObject().put("count", raw),
            "count", 0L..100_000_000L
        )
        fun global(raw: String) =
            GlobalStatsCache.parseGlobalStatsDocument(
                true,
                mapOf(
                    "totalCount" to raw,
                    "userCount" to 1L
                ),
                fetchedAt
            )
        for (bad in listOf(
            ",100", "100,", "1,,000", "-,100",
            "100d", "100f", "0x1.0p4"
        )) {
            assertNull(bad, bounded(bad))
            assertNull(
                bad,
                DuroodRepository.salvageCloudLong(bad)
            )
            assertNull(bad, global(bad))
        }
        for (grouped in listOf(
            "1,000", "1'000", "1 000",
            "1\u00A0000", "1_000", "1\uFF0C000"
        )) {
            assertEquals(grouped, 1_000L, bounded(grouped))
            assertEquals(
                grouped,
                1_000L,
                DuroodRepository.salvageCloudLong(grouped)
            )
            assertEquals(
                grouped, 1_000L, global(grouped)?.totalCount
            )
        }
        // Guards: exponent, negative salvage,
        // fractional rejects.
        assertEquals(100_000L, global("1e5")?.totalCount)
        assertEquals(
            -1_000L,
            DuroodRepository.salvageCloudLong("-1,000")
        )
        assertNull(global("1.5"))
        assertNull(bounded("1.5"))
    }

    // F6: badge Nd + fullwidth colon/semicolon
    // parse, stamp preserved.
    @Test
    fun badgeNdFullwidthParse() {
        val now = 1_767_225_600_000L
        val ndNow = now.toString().map {
            '\u0660' + (it - '0')
        }.joinToString("")
        assertEquals(
            mapOf(1 to now, 2 to now),
            MilestoneBadgeManager.parseTimestamps(
                "\u0661\uFF1A$ndNow\uFF1B" +
                    "\u0662\uFF1A$now",
                nowMillis = now
            )
        )
        // ASCII guard unchanged.
        assertEquals(
            mapOf(1 to now),
            MilestoneBadgeManager.parseTimestamps(
                "1:$now", nowMillis = now
            )
        )
    }

    // F7: remaining Cc space-converts (never
    // joins); tatweel-only is not a name,
    // embedded tatweel stays.
    @Test
    fun nameCcAndTatweel() {
        for (control in listOf(
            "\u0007", "\u0008", "\u001B",
            "\u007F", "\u0080", "\u009F"
        )) {
            assertEquals(
                "Ali Rza",
                boundedCleanedNameOrNull(
                    "Ali${control}Rza"
                )
            )
            assertEquals(
                "Ali Rza",
                stripInvisibleNameChars(
                    "Ali${control}Rza"
                )
            )
        }
        assertNull(
            boundedCleanedNameOrNull(
                "\u0640\u0640\u0640"
            )
        )
        assertEquals(
            "Friend",
            boundedNameForDisplay("\u0640", "Friend")
        )
        assertEquals(
            "Ali\u0640Rza",
            boundedCleanedNameOrNull("Ali\u0640Rza")
        )
    }

    // F8: years decimal separators; update
    // BOM strip.
    @Test
    fun yearsSeparatorsAndUpdateBom() {
        for (sep in listOf(
            "\uFF0E", "\u060C", "\u00B7", "\uFF0C",
            ",", "\u066B", "."
        )) {
            assertEquals(
                sep,
                "1.5",
                normalizeYearsInput("1${sep}5")
            )
        }
        val json = "{\"versionCode\":200," +
            "\"versionName\":\"2.0\"," +
            "\"apkUrl\":\"https://example.com/a.apk\"}"
        assertEquals(
            200,
            DriveVersionJsonUpdateSource
                .parseVersionJson("\uFEFF$json")
                ?.versionCode
        )
        assertEquals(
            200,
            DriveVersionJsonUpdateSource
                .parseVersionJson(" \uFEFF$json")
                ?.versionCode
        )
        assertEquals(
            200,
            DriveVersionJsonUpdateSource
                .parseVersionJson(json)?.versionCode
        )
    }
}
