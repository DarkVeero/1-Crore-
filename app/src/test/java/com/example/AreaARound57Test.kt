package com.example

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.isInvisibleFormatCodePoint
import com.example.announcements.stripUrlFormatControls
import com.example.badges.MilestoneBadgeManager
import com.example.data.BackupCodec
import com.example.data.DuroodRepository
import com.example.data.GlobalStatsCache
import com.example.data.local.healedBoundedMillis
import com.example.data.local.stampNeedsHeal
import com.example.qa.parseConfigLanguages
import com.example.qa.parseQaConfigData
import com.example.ui.components.isPlausibleSyncMillis
import com.example.ui.plausibleDisplayMillis
import com.example.ui.screens.CreateGroupDialog
import com.example.ui.screens.SetupScreen
import com.example.ui.screens.acceptNameInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 57 Area A regression tests (written, not
// run here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaARound57Test {

    @get:Rule
    val composeTestRule = createComposeRule()

    // F1: embedded U+180F / U+17B4 / U+17B5 strip
    // through BOTH the name predicate and the
    // announcement label predicate (ONE class);
    // legit airaab on a real base stays.
    @Test
    fun embeddedMarksStripBothPredicates() {
        for (mark in listOf("\u180F", "\u17B4", "\u17B5")) {
            assertTrue(
                isInvisibleNameCodePoint(mark[0].code)
            )
            assertTrue(
                isInvisibleFormatCodePoint(mark[0].code)
            )
            // Round 61: embedded invisible space-
            // converts in the name predicate.
            assertEquals(
                "No or",
                stripInvisibleNameChars("No${mark}or")
            )
            assertEquals(
                "Noor",
                stripUrlFormatControls("No${mark}or")
            )
            // Mark-only name reads empty (fallback).
            assertEquals("", stripInvisibleNameChars(mark))
        }
        val airaab = "مُحَمَّد"
        assertEquals(airaab, stripInvisibleNameChars(airaab))
        assertEquals(airaab, stripUrlFormatControls(airaab))
    }

    // F2: dialogs judge the CLEANED length — a
    // paste of 61 RLOs + "Noor" is accepted and
    // keeps Noor (group/setup/settings/custom
    // share acceptNameInput); real over-limit
    // and mega pastes still refuse, bounded.
    @Test
    fun dialogsAcceptCleanedLength() {
        val paste = "\u202E".repeat(61) + "Noor"
        assertTrue(acceptNameInput(paste, "", 60))
        assertTrue(acceptNameInput(paste, "", 80))
        assertEquals(
            "Noor", boundedCleanedNameOrNull(paste, 60)
        )
        // Invisible-only: accepted so the dialog
        // shows its blank error, input kept.
        assertTrue(
            acceptNameInput("\u202E".repeat(61), "", 60)
        )
        // Real over-limit still refuses.
        assertFalse(acceptNameInput("a".repeat(61), "", 60))
        assertFalse(acceptNameInput("a".repeat(81), "", 80))
        // Mega paste refuses on the raw bound,
        // never scanned whole.
        assertFalse(
            acceptNameInput(
                " ".repeat(100_000) + "Ali", "", 60
            )
        )
        assertFalse(
            acceptNameInput(
                "\u202E".repeat(100_000) + "Noor", "", 60
            )
        )
        // Shortening an over-limit stored name
        // stays allowed (anti-freeze).
        val stored = "a".repeat(70)
        assertTrue(
            acceptNameInput(stored.dropLast(1), stored, 60)
        )
    }

    // F2 (UI): Setup paste keeps Noor.
    @Test
    fun setupPasteKeepsNoor() {
        composeTestRule.setContent {
            MaterialTheme {
                SetupScreen(
                    initialName = "",
                    onCompleteSetup = { _, _ -> }
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("setup_name_input")
            .performTextReplacement(
                "\u202E".repeat(61) + "Noor"
            )
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(
            "Noor", substring = true
        ).assertExists()
    }

    // F2 (UI): Create-group paste keeps Noor
    // (the old truncate(60) kept only RLOs).
    @Test
    fun createGroupPasteKeepsNoor() {
        composeTestRule.setContent {
            MaterialTheme {
                CreateGroupDialog(
                    onDismiss = {},
                    onCreate = { _, _, _, _, _, _, _, _ -> }
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag(
            "create_group_name_input"
        ).performTextReplacement(
            "\u202E".repeat(61) + "Noor"
        )
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(
            "Noor", substring = true
        ).assertExists()
    }

    // F3: milestone false judge — NaN/Inf not
    // sent, every zero string form false, mega
    // strings judged bounded.
    @Test
    fun milestoneFalseJudgeEdges() {
        val falseValues = listOf<Any?>(
            null, false, 0, 0.0, -0.0,
            Double.NaN, Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY,
            "", "false", "no", "0", "0.0", "00",
            "-0", "-0.00", "+0", "NaN", "Infinity",
            "inf", "-inf", "  false  ",
            " ".repeat(100) + "false"
        )
        for (value in falseValues) {
            assertTrue(
                "expected false: $value",
                GlobalStatsCache
                    .isExplicitFalseMilestoneValue(value)
            )
        }
        val sentValues = listOf<Any?>(
            true, 1, 1_700_000_000_000L, "true",
            "1700000000000", "x".repeat(100_000)
        )
        for (value in sentValues) {
            assertFalse(
                "expected sent: $value",
                GlobalStatsCache
                    .isExplicitFalseMilestoneValue(value)
            )
        }
        assertEquals(
            emptyList<Long>(),
            GlobalStatsCache.parseMilestoneList(
                mapOf("100000" to Double.NaN)
            )
        )
        assertEquals(
            emptyList<Long>(),
            GlobalStatsCache.parseMilestoneList(
                mapOf("100000" to "0.0")
            )
        )
        assertEquals(
            listOf(100_000L),
            GlobalStatsCache.parseMilestoneList(
                mapOf("100000" to true)
            )
        )
    }

    // F3: one-shot Iterable judged in ONE pass;
    // unbounded all-false map capped (falls
    // through to the alias instead of scanning
    // every value / shadowing it).
    @Test
    fun milestoneOneShotAndMapCap() {
        class OneShot(
            private val items: List<Any?>
        ) : Iterable<Any?> {
            var calls = 0
            override fun iterator(): Iterator<Any?> {
                calls++
                check(calls == 1) { "second pass" }
                return items.iterator()
            }
        }
        val real = OneShot(listOf(100_000L))
        assertEquals(
            listOf(100_000L),
            GlobalStatsCache.parseMilestoneAliases(
                mapOf("sentMilestones" to real)
            )
        )
        assertEquals(1, real.calls)
        // Junk-only one-shot falls through.
        val junk = OneShot(listOf("junk"))
        assertEquals(
            listOf(5L),
            GlobalStatsCache.parseMilestoneAliases(
                mapOf(
                    "sentMilestones" to junk,
                    "milestonesSent" to listOf(5L)
                )
            )
        )
        assertEquals(1, junk.calls)
        // Empty one-shot is legit empty, wins.
        val empty = OneShot(emptyList())
        assertEquals(
            emptyList<Long>(),
            GlobalStatsCache.parseMilestoneAliases(
                mapOf(
                    "sentMilestones" to empty,
                    "milestonesSent" to listOf(5L)
                )
            )
        )
        assertEquals(1, empty.calls)
        // All-false map past the cap: not a
        // legit-empty verdict, alias wins.
        val hugeFalseMap = (1..1_001).associate {
            it.toString() to false
        }
        assertEquals(
            listOf(5L),
            GlobalStatsCache.parseMilestoneAliases(
                mapOf(
                    "sentMilestones" to hugeFalseMap,
                    "milestonesSent" to listOf(5L)
                )
            )
        )
        // All-false map within the cap still
        // wins as legit empty.
        assertEquals(
            emptyList<Long>(),
            GlobalStatsCache.parseMilestoneAliases(
                mapOf(
                    "sentMilestones" to
                        mapOf("100000" to false),
                    "milestonesSent" to listOf(5L)
                )
            )
        )
    }

    // F5: comma thousands-list ambiguity.
    @Test
    fun milestoneCommaThousandsList() {
        assertEquals(
            listOf(50_000L, 100_000L),
            GlobalStatsCache.parseMilestoneScalar(
                "50,000,100,000"
            )
        )
        assertEquals(
            listOf(50_000L, 100_000L),
            GlobalStatsCache.parseMilestoneList(
                listOf("50,000,100,000")
            )
        )
        // Single thousands forms stay single.
        assertEquals(
            listOf(1_000_000L),
            GlobalStatsCache.parseMilestoneScalar(
                "1,000,000"
            )
        )
        assertEquals(
            listOf(100_000L),
            GlobalStatsCache.parseMilestoneScalar(
                "100,000"
            )
        )
        assertEquals(
            listOf(100_200L),
            GlobalStatsCache.parseMilestoneScalar(
                "100,200"
            )
        )
        // Plain and mixed lists.
        assertEquals(
            listOf(100_000L, 200_000L),
            GlobalStatsCache.parseMilestoneScalar(
                "100000,200000"
            )
        )
        assertEquals(
            listOf(50_000L, 100_000L),
            GlobalStatsCache.parseMilestoneScalar(
                "50000,100,000"
            )
        )
        // The cache format is a known plain
        // list — its judge does not re-read it
        // as thousands.
        assertEquals(
            listOf(100L, 200L),
            GlobalStatsCache.parseCachedMilestones(
                "100,200"
            )
        )
    }

    // F4: QaConfig languages string + keys,
    // honour / fail-closed, kebab twins.
    @Test
    fun qaConfigLanguagesAndKebab() {
        assertEquals(
            listOf("ur"),
            parseConfigLanguages(
                mapOf("languages" to "urdu")
            )
        )
        assertEquals(
            listOf("ur", "en"),
            parseConfigLanguages(
                mapOf("languages" to "ur,en")
            )
        )
        assertEquals(
            listOf("ur", "en"),
            parseConfigLanguages(
                mapOf("languages" to "urdu english")
            )
        )
        // Unrecognised string fails closed,
        // never the defaults.
        assertEquals(
            emptyList<String>(),
            parseConfigLanguages(
                mapOf("languages" to "klingon")
            )
        )
        assertEquals(
            emptyList<String>(),
            parseConfigLanguages(
                mapOf("languages" to 42)
            )
        )
        assertEquals(
            emptyList<String>(),
            parseConfigLanguages(
                mapOf(
                    "languages" to "x".repeat(100_000)
                )
            )
        )
        // Absent / blank keeps defaults.
        assertEquals(
            listOf("ur", "en", "ar"),
            parseConfigLanguages(emptyMap())
        )
        assertEquals(
            listOf("ur", "en", "ar"),
            parseConfigLanguages(
                mapOf("languages" to "  ")
            )
        )
        // Supported / language keys, every form.
        assertEquals(
            listOf("en"),
            parseConfigLanguages(
                mapOf(
                    "supported_languages" to
                        listOf("english")
                )
            )
        )
        assertEquals(
            listOf("ar"),
            parseConfigLanguages(
                mapOf(
                    "supportedLanguages" to "arabic"
                )
            )
        )
        assertEquals(
            listOf("ur"),
            parseConfigLanguages(
                mapOf(
                    "supported-languages" to
                        listOf("ur")
                )
            )
        )
        assertEquals(
            listOf("ur"),
            parseConfigLanguages(
                mapOf("language" to "urdu")
            )
        )
        // Present malformed canonical never
        // falls through to the alias behind it.
        assertEquals(
            emptyList<String>(),
            parseConfigLanguages(
                mapOf(
                    "languages" to "klingon",
                    "language" to "urdu"
                )
            )
        )
        // Kebab twins for every other key.
        val config = parseQaConfigData(
            mapOf(
                "ai-enabled" to false,
                "ai-book-instruction" to "Book rule",
                "ai-book-rerank-instruction" to
                    "Rerank rule",
                "ai-topic-instruction" to "Topic rule",
                "ai-ask-find-instruction" to
                    "Find rule",
                "ai-book-topic-instruction" to
                    "Book topic rule",
                "empty-state-text" to "Soon",
                "share-label" to "Share now",
                "website-button-text" to "Visit",
                "website-url" to "https://example.com",
                "languages" to "ur,en"
            )
        )
        assertFalse(config.aiEnabled)
        assertEquals("Book rule", config.aiBookInstruction)
        assertEquals(
            "Rerank rule", config.aiBookRerankInstruction
        )
        assertEquals(
            "Topic rule", config.aiTopicInstruction
        )
        assertEquals(
            "Find rule", config.aiAskFindInstruction
        )
        assertEquals(
            "Book topic rule",
            config.aiBookTopicInstruction
        )
        assertEquals("Soon", config.emptyStateText)
        assertEquals("Share now", config.shareLabel)
        assertEquals("Visit", config.websiteButtonText)
        assertEquals(
            "https://example.com", config.websiteUrl
        )
        assertEquals(listOf("ur", "en"), config.languages)
    }

    // F6: badge timestamps plausible range —
    // reject at parse/display, heal at sync.
    @Test
    fun badgeTimestampsPlausibleRejectHeal() {
        // A realistic past stamp: the heal judge
        // passes a legit caller now through.
        val now = 1_700_000_000_000L
        assertEquals(
            mapOf(1 to now),
            MilestoneBadgeManager.parseTimestamps(
                "1:$now;2:1;3:${Long.MAX_VALUE};" +
                    "4:${now + 8L * 24 * 3600 * 1000}",
                nowMillis = now
            )
        )
        val progress =
            MilestoneBadgeManager.evaluatePureProgress(
                mainDuroodTotalCount = 100_000L,
                earnedTimestamps = mapOf(
                    1 to 1L, 2 to now
                ),
                nowMillis = now
            )
        assertEquals(
            mapOf(2 to now), progress.earnedTimestamps
        )
        // Sync heals a corrupt stored stamp.
        val context: Context =
            ApplicationProvider.getApplicationContext()
        MilestoneBadgeManager.resetForTest(context)
        val prefs = context.getSharedPreferences(
            "one_crore_milestone_badges_prefs",
            Context.MODE_PRIVATE
        )
        prefs.edit()
            .putInt("earned_tier_healuser", 1)
            .putString(
                "timestamps_healuser", "1:1"
            )
            .commit()
        val healed =
            MilestoneBadgeManager.syncAndGetProgress(
                context, "healuser", 50_000L,
                nowMillis = now
            )
        assertEquals(
            mapOf(1 to now), healed.earnedTimestamps
        )
        assertEquals(
            "1:$now",
            prefs.getString("timestamps_healuser", null)
        )
        MilestoneBadgeManager.resetForTest(context)
    }

    // F7: plausible bounds saturate at Long.MAX
    // instead of wrapping negative.
    // Round 60 Area A F1: every bound ALSO
    // caps at the 2100 ceiling — a MAX wall
    // no longer makes a MAX stamp plausible
    // on ANY judge (backup / display / sync /
    // global fetched+server included).
    @Test
    fun plausibleBoundsSaturate() {
        val nearMax = Long.MAX_VALUE - 10L
        val stamp = Long.MAX_VALUE - 5L
        val ceiling = 4_102_444_800_000L
        assertFalse(
            GlobalStatsCache.isPlausibleFetchedAt(
                stamp, nearMax
            )
        )
        assertTrue(
            GlobalStatsCache.isFutureFetchedAt(
                stamp, nearMax
            )
        )
        assertEquals(
            0L,
            GlobalStatsCache
                .boundedServerUpdatedAtMillis(
                    stamp, nearMax
                )
        )
        assertEquals(
            ceiling,
            BackupCodec.maxAllowedMillis(nearMax)
        )
        assertFalse(
            BackupCodec.isAllowedMillis(stamp, nearMax)
        )
        // Ceiling itself still plausible /
        // allowed under a MAX wall.
        assertTrue(
            GlobalStatsCache.isPlausibleFetchedAt(
                ceiling, nearMax
            )
        )
        assertTrue(
            BackupCodec.isAllowedMillis(ceiling, nearMax)
        )
        // Round 59 Area A F6: the heal family
        // caps at the 2100 ceiling — a MAX wall
        // no longer makes a MAX stamp plausible.
        assertTrue(stampNeedsHeal(stamp, nearMax))
        assertEquals(
            4_102_444_800_000L,
            healedBoundedMillis(Long.MAX_VALUE, nearMax)
        )
        assertEquals(
            null, plausibleDisplayMillis(stamp, nearMax)
        )
        assertFalse(isPlausibleSyncMillis(stamp, nearMax))
        assertEquals(
            ceiling,
            plausibleDisplayMillis(ceiling, nearMax)
        )
        assertTrue(isPlausibleSyncMillis(ceiling, nearMax))
        assertEquals(
            4_102_444_800_000L,
            DuroodRepository.boundedCloudMillis(
                Long.MAX_VALUE, nearMax
            )
        )
        assertFalse(
            MilestoneBadgeManager
                .isPlausibleBadgeTimestamp(stamp, nearMax)
        )
    }
}
