package com.example

import com.example.badges.MilestoneBadgeManager
import com.example.data.BackupCodec
import com.example.data.DuroodRepository
import com.example.data.GlobalStatsCache
import com.example.data.local.healedBoundedMillis
import com.example.data.local.healedWriteStamp
import com.example.data.local.nameNeedsHeal
import com.example.data.local.stampNeedsHeal
import com.example.qa.parseAiEnabled
import com.example.qa.parseConfigLanguages
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 59 Area A regression tests (written, not
// run here — Gradle is blocked in this cell).
// Triage C: org.json / SettingsScreen clinit need Android shadows.
@RunWith(RobolectricTestRunner::class)
class AreaARound59Test {

    // F1: enable_ai / enable-ai / gemini_enabled
    // / gemini-enabled explicit OFF honoured
    // (was ignored, AI failed open); canonical
    // first-present still wins.
    @Test
    fun aiEnabledSnakeKebabAliases() {
        for (key in listOf(
            "enable_ai", "enable-ai",
            "gemini_enabled", "gemini-enabled"
        )) {
            assertFalse(key, parseAiEnabled(mapOf(key to false)))
            assertTrue(key, parseAiEnabled(mapOf(key to true)))
            // Malformed still fails closed.
            assertFalse(key, parseAiEnabled(mapOf(key to "false")))
        }
        // Canonical guard: aiEnabled wins over
        // every alias behind it, both ways.
        assertTrue(
            parseAiEnabled(
                mapOf(
                    "aiEnabled" to true,
                    "enable_ai" to false,
                    "gemini-enabled" to false
                )
            )
        )
        assertFalse(
            parseAiEnabled(
                mapOf(
                    "aiEnabled" to false,
                    "enable_ai" to true
                )
            )
        )
        // Absent/null keeps the legacy default.
        assertTrue(parseAiEnabled(emptyMap()))
        assertTrue(
            parseAiEnabled(mapOf("enable_ai" to null))
        )
    }

    // F2: Nd numeric judges — total / backup /
    // salvage accept Nd digits and the Arabic
    // thousands separator; No superscripts
    // reject; ASCII comma / 1e5 / fractional /
    // NaN / caps unchanged.
    @Test
    fun ndNumericJudges() {
        val fetchedAt = 1_767_225_600_000L
        // Nd total with U+066C thousands, Nd users.
        val doc = GlobalStatsCache.parseGlobalStatsDocument(
            true,
            mapOf(
                "totalCount" to
                    "\u0665\u0660\u066C\u0660\u0660\u0660",
                "userCount" to "\u0661\u0662"
            ),
            fetchedAt
        )
        assertEquals(50_000L, doc?.totalCount)
        assertEquals(12L, doc?.userCount)
        // Plain Nd milestone scalar (no comma).
        assertEquals(
            listOf(50_000L),
            GlobalStatsCache.parseMilestoneScalar(
                "\u0665\u0660\u0660\u0660\u0660"
            )
        )
        // Backup boundedLong: Nd + U+066C, ASCII
        // comma twin, fractional Nd rejects.
        fun bounded(raw: String) = BackupCodec.boundedLong(
            JSONObject().put("count", raw),
            "count", 0L..100_000_000L
        )
        assertEquals(50_000L, bounded("\u0665\u0660\u066C\u0660\u0660\u0660"))
        assertEquals(1_000L, bounded("1,000"))
        assertNull(bounded("\u0661\u066B\u0665"))
        assertNull(bounded("1.5"))
        // Salvage: Nd + separator, negative Nd.
        assertEquals(
            50_000L,
            DuroodRepository.salvageCloudLong(
                "\u0665\u0660\u066C\u0660\u0660\u0660"
            )
        )
        assertEquals(
            -123L,
            DuroodRepository.salvageCloudLong(
                "-\u0661\u0662\u0663"
            )
        )
        assertNull(
            DuroodRepository.salvageCloudLong("\u0661\u066B\u0665")
        )
        // No superscript is not a count digit,
        // in any judge.
        assertNull(
            GlobalStatsCache.parseGlobalStatsDocument(
                true,
                mapOf(
                    "totalCount" to "\u2075\u2070",
                    "userCount" to 1L
                ),
                fetchedAt
            )
        )
        assertNull(bounded("\u2075\u2070"))
        assertNull(
            DuroodRepository.salvageCloudLong("\u2075\u2070")
        )
        assertEquals(
            emptyList<Long>(),
            GlobalStatsCache.parseMilestoneList(
                listOf("\u2075\u2070,\u2070\u2070\u2070")
            )
        )
        // Guards: ASCII comma, 1e5, fractional,
        // NaN, cap.
        val guards = GlobalStatsCache
            .parseGlobalStatsDocument(
                true,
                mapOf(
                    "totalCount" to "1e5",
                    "userCount" to "1,000"
                ),
                fetchedAt
            )
        assertEquals(100_000L, guards?.totalCount)
        assertEquals(1_000L, guards?.userCount)
        for (bad in listOf("1.5", "NaN", "\u0661\u066B\u0665")) {
            assertNull(
                bad,
                GlobalStatsCache.parseGlobalStatsDocument(
                    true,
                    mapOf(
                        "totalCount" to bad,
                        "userCount" to 1L
                    ),
                    fetchedAt
                )
            )
        }
        assertNull(
            GlobalStatsCache.parseGlobalStatsDocument(
                true,
                mapOf(
                    "totalCount" to "9999999999999",
                    "userCount" to 1L
                ),
                fetchedAt
            )
        )
    }

    // F3: joined list entries split; backslash /
    // bullet / middot / ~ = # @ * / ZWSP / ZWNJ
    // separate; hyphen stays out.
    @Test
    fun configLanguagesJoinedEntries() {
        assertEquals(
            listOf("ur", "en"),
            parseConfigLanguages(
                mapOf("languages" to listOf("ur,en"))
            )
        )
        assertEquals(
            listOf("ur", "en", "ar"),
            parseConfigLanguages(
                mapOf(
                    "languages" to
                        listOf("ur,en", "ar")
                )
            )
        )
        for (sep in listOf(
            "\\", "\u2022", "\u00B7", "~", "=",
            "#", "@", "*", "\u200B", "\u200C"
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
        // Span cap guard: a sole over-cap
        // entry still fails closed.
        assertTrue(
            parseConfigLanguages(
                mapOf(
                    "languages" to listOf(
                        "English (" + "x".repeat(55) + ")"
                    )
                )
            ).isEmpty()
        )
        // Guards: roman-urdu one language,
        // English (US) reads en, both shapes.
        assertEquals(
            listOf("ur"),
            parseConfigLanguages(
                mapOf(
                    "languages" to listOf("roman-urdu")
                )
            )
        )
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
        assertEquals(
            listOf("en"),
            parseConfigLanguages(
                mapOf("languages" to "English (US)")
            )
        )
    }

    // F4: milestone false — surrogate Nd zero,
    // Cf/punctuation-trimmed false, status
    // forms; true / timestamp / nonzero sent.
    @Test
    fun milestoneFalseForms() {
        for (falseForm in listOf(
            // Surrogate Nd zeros U+1D7CE / U+104A0.
            "\uD835\uDFCE", "\uD801\uDCA0",
            "\u200Bfalse", "false.", "(false)",
            "[false]", "\u200Cfalse\u200C",
            "hidden", "void", "revoked",
            "expired", "suspended", "frozen",
            "inactive", "disable", "unsent",
            "not sent", "not_sent", "null",
            "n/a", "on_hold",
            "\u0660\u066C\u0660\u0660\u0660"
        )) {
            assertTrue(
                falseForm,
                GlobalStatsCache
                    .isExplicitFalseMilestoneValue(
                        falseForm
                    )
            )
        }
        // Guards: sent forms stay sent.
        for (sentForm in listOf(
            "true", "sent", "on", "1",
            "\u0661", "1767225600000",
            // No superscript zero is not zero.
            "\u2070"
        )) {
            assertFalse(
                sentForm,
                GlobalStatsCache
                    .isExplicitFalseMilestoneValue(
                        sentForm
                    )
            )
        }
        assertFalse(
            GlobalStatsCache
                .isExplicitFalseMilestoneValue(
                    1_767_225_600_000L
                )
        )
        // Map shape: status value is not sent.
        assertEquals(
            listOf(200_000L),
            GlobalStatsCache.parseMilestoneAliases(
                mapOf(
                    "sentMilestones" to mapOf(
                        "100000" to "hidden",
                        "200000" to "sent"
                    )
                )
            )
        )
    }

    // F5: whitespace controls space-convert
    // (words never join), runs collapse,
    // converted edge space trims; ZWNJ /
    // airaab / Co / RLO guards unchanged.
    @Test
    fun nameWhitespaceControls() {
        for (control in listOf(
            "\n", "\t", "\r", "\u000B", "\u000C",
            "\u0085", "\u2028", "\u2029"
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
        // Collapse mixed runs, trim converted
        // edges (no trailing space).
        assertEquals(
            "Ali Rza",
            stripInvisibleNameChars("Ali \n\t Rza")
        )
        assertEquals(
            "Ali",
            stripInvisibleNameChars("Ali\n")
        )
        assertEquals(
            "Ali",
            stripInvisibleNameChars("Ali\u2028")
        )
        assertEquals(
            "Ali",
            boundedNameForDisplay("Ali\n", "Friend")
        )
        assertTrue(nameNeedsHeal("Ali\nRza"))
        // Typed padding rides verbatim.
        assertEquals(
            " Ali ",
            boundedNameForDisplay(" Ali ", "Friend")
        )
        // Guards: internal ZWNJ, airaab, Co
        // strip, RLO strip.
        val zwnj = "\u0639\u0644\u06CC\u200C\u0631\u0636\u0627"
        assertEquals(
            zwnj, boundedCleanedNameOrNull(zwnj)
        )
        val airaab = "\u0645\u064F\u062D\u064E\u0645\u064E\u0651\u062F"
        assertEquals(
            airaab, boundedCleanedNameOrNull(airaab)
        )
        assertEquals(
            "Ali Rza",
            boundedCleanedNameOrNull("Ali\uE000Rza")
        )
        assertEquals(
            "Ali Rza",
            boundedCleanedNameOrNull("Ali\u202ERza")
        )
    }

    // F6: plausible ceiling 2100 for healed
    // stamps / stampNeedsHeal / badge; badge
    // parse trims padded parts; legit now and
    // ancient guards unchanged.
    @Test
    fun healedStampsCeilingAndBadgeTrim() {
        val ceiling = 4_102_444_800_000L
        val now = 1_767_225_600_000L
        // Wall at MAX no longer poisons.
        assertTrue(
            stampNeedsHeal(Long.MAX_VALUE, Long.MAX_VALUE)
        )
        assertFalse(stampNeedsHeal(ceiling, Long.MAX_VALUE))
        assertEquals(
            ceiling,
            healedWriteStamp(111L, Long.MAX_VALUE)
        )
        assertEquals(
            ceiling,
            healedWriteStamp(Long.MAX_VALUE, Long.MAX_VALUE)
        )
        assertEquals(
            ceiling,
            healedBoundedMillis(Long.MAX_VALUE, Long.MAX_VALUE)
        )
        assertEquals(
            ceiling,
            DuroodRepository.boundedCloudMillis(
                Long.MAX_VALUE, Long.MAX_VALUE
            )
        )
        assertFalse(
            MilestoneBadgeManager
                .isPlausibleBadgeTimestamp(
                    Long.MAX_VALUE, Long.MAX_VALUE
                )
        )
        assertEquals(
            ceiling,
            MilestoneBadgeManager.healedBadgeTimestamp(
                111L, Long.MAX_VALUE
            )
        )
        // Badge parse: padded parts read, the
        // real stamp is not overwritten.
        assertEquals(
            mapOf(1 to now, 2 to now),
            MilestoneBadgeManager.parseTimestamps(
                " 1 : $now ; 2:$now ",
                nowMillis = now
            )
        )
        // Guards: legit now passes everywhere,
        // ancient still heals / reads unknown.
        assertFalse(stampNeedsHeal(now, now))
        assertFalse(stampNeedsHeal(0L, now))
        assertTrue(stampNeedsHeal(111L, now))
        assertEquals(now, healedWriteStamp(now, now))
        assertEquals(now, healedBoundedMillis(now, now))
        assertEquals(
            0L, healedBoundedMillis(111L, now)
        )
        assertEquals(
            now,
            DuroodRepository.boundedCloudMillis(now, now)
        )
        assertTrue(
            MilestoneBadgeManager
                .isPlausibleBadgeTimestamp(now, now)
        )
    }
}
