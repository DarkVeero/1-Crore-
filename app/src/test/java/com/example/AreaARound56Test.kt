package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.badges.MilestoneBadgeManager
import com.example.data.BackupCodec
import com.example.data.DuroodRepository
import com.example.data.GlobalStatsCache
import com.example.data.local.AppDatabase
import com.example.data.local.DailyCountEntity
import com.example.data.local.UserProfileEntity
import com.example.groups.GroupLogic
import com.example.groups.GroupRepository
import com.example.ui.computeStartDateFormatted
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 56 Area A regression tests (written, not
// run here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaARound56Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase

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

    private fun repository(): DuroodRepository =
        DuroodRepository(
            localDb = db,
            firestore = FirebaseFirestore.getInstance(),
            auth = FirebaseAuth.getInstance()
        )

    // F1 P2: group/member/zikr names invisible-only
    // fell through canonical/sanitize/backup judges.
    @Test
    fun groupNamesInvisibleFallbackLegitStay() {
        assertEquals(
            "1 Crore Group",
            GroupRepository.canonicalGroupName(
                "\u202E", "1 Crore Group"
            )
        )
        assertEquals(
            "Friend",
            GroupRepository.canonicalGroupName(
                "\u0378\u200B", "Friend"
            )
        )
        assertEquals(
            "",
            GroupRepository.canonicalGroupName("\u064B", "")
        )
        assertEquals(
            "Rza evil",
            GroupRepository.canonicalGroupName(
                "Rza\u202Eevil", "Friend"
            )
        )
        val urduZwnj = "محمد\u200Cرضا"
        assertEquals(
            urduZwnj,
            GroupRepository.canonicalGroupName(
                urduZwnj, "Friend"
            )
        )
        // Message sanitize twin.
        assertEquals(
            "Member",
            GroupLogic.sanitizeNameForMessage(
                "\u202E\u0378", "Member"
            )
        )
        assertEquals(
            "Ali Rza",
            GroupLogic.sanitizeNameForMessage(
                "Ali\n\u202ERza", "Member"
            )
        )
        assertEquals(
            urduZwnj,
            GroupLogic.sanitizeNameForMessage(
                urduZwnj, "Member"
            )
        )
        // Pending rename replay twin.
        assertNull(
            GroupRepository.pendingRenameReplayName("\u202E")
        )
        assertEquals(
            "Rza",
            GroupRepository.pendingRenameReplayName(
                "Rza\u202E"
            )
        )
        // Backup groups: invisible-only name drops +
        // counts on decode; legit group kept.
        val payload = BackupCodec.decode(
            """
            {
              "profile": {"displayName": "Tester"},
              "dailyCounts": [],
              "customCounters": [],
              "groups": [
                {"id": "g1", "name": "\u202E",
                 "inviteCode": "ABC123"},
                {"id": "g2", "name": "Real Group",
                 "inviteCode": "XYZ789"}
              ]
            }
            """.trimIndent()
        )
        assertEquals(1, payload.droppedGroups)
        assertEquals(1, payload.groups.size)
        assertEquals(
            "g2", payload.groups[0].optString("id")
        )
        // Encode refuses an invisible-only group name.
        try {
            BackupCodec.encode(
                profile = null,
                days = emptyList(),
                customCounters = emptyList(),
                groups = listOf(
                    org.json.JSONObject()
                        .put("id", "g1")
                        .put("name", "\u202E")
                )
            )
            fail("invisible group name must refuse encode")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    // F2 P2: invisible-only dialog names — repository
    // success only when a real name saved.
    @Test
    fun nameSaveSuccessOnlyWhenSaved() = runBlocking {
        db.userProfileDao().upsertProfile(
            UserProfileEntity(
                userId = "u1", displayName = "Old",
                setupCompleted = true
            )
        )
        assertFalse(
            repository().updateDisplayName("u1", "\u202E")
        )
        assertEquals(
            "Old",
            db.userProfileDao().getProfile("u1")
                ?.displayName
        )
        assertTrue(
            repository().updateDisplayName(
                "u1", "Rza\u202E"
            )
        )
        assertEquals(
            "Rza",
            db.userProfileDao().getProfile("u1")
                ?.displayName
        )
        // Setup: invisible-only + no existing real
        // name does not complete; legit completes.
        assertFalse(
            repository().completeSetup(
                "u2", "\u0378", 2600
            )
        )
        assertNull(db.userProfileDao().getProfile("u2"))
        assertTrue(
            repository().completeSetup("u2", "Bilal", 2600)
        )
        assertEquals(
            true,
            db.userProfileDao().getProfile("u2")
                ?.setupCompleted
        )
        Unit
    }

    // F3 P3: speakable edges + embedded Mn invisibles;
    // legit airaab / embedded Mc preserved.
    @Test
    fun speakableEdgesAndEmbeddedMarks() {
        // Only -> empty/fallback: Mc, Hangul fillers,
        // Braille blank, FFFC, VS, FVS, honorific, CGJ.
        listOf(
            "\u093E", "\u3164", "\u115F", "\uFFA0",
            "\u2800", "\uFFFC", "\uFE0F", "\u180B",
            "\u0610", "\u034F"
        ).forEach { only ->
            assertEquals(
                "Friend",
                boundedNameForDisplay(only, "Friend")
            )
            assertNull(boundedCleanedNameOrNull(only))
        }
        // Embedded Mn invisibles strip.
        // Round 62 Area A F8: between letters
        // they are a word boundary, never a
        // join.
        assertEquals(
            "R za", boundedCleanedNameOrNull("R\u034Fza")
        )
        assertEquals(
            "Rza", boundedCleanedNameOrNull("Rza\uFE0F")
        )
        assertEquals(
            "R za", boundedCleanedNameOrNull("R\u180Bza")
        )
        assertEquals(
            "Rza", boundedCleanedNameOrNull("Rza\u0610")
        )
        // Legit airaab on a real base stays whole.
        val airaab = "مُحَمَّد"
        assertEquals(
            airaab, boundedCleanedNameOrNull(airaab)
        )
        assertEquals(
            airaab,
            boundedNameForDisplay(airaab, "Friend")
        )
        // Embedded Mc (vowel sign) stays.
        assertEquals(
            "का", boundedCleanedNameOrNull("का")
        )
        // Embedded Braille blank keeps blank width.
        assertEquals(
            "Ali\u2800Rza",
            boundedCleanedNameOrNull("Ali\u2800Rza")
        )
    }

    // F4 P3: window-before-strip truncated real names
    // / backup refused them.
    @Test
    fun stripLargerWindowBeforeCap() {
        val buried = "R" + "\u202E".repeat(200) + "za"
        assertEquals("R za", boundedCleanedNameOrNull(buried)) // Round 61 space-convert
        assertEquals(
            "R za", boundedNameForDisplay(buried, "Friend")
        )
        assertEquals(
            "R za", BackupCodec.boundedBackupNameSpan(buried)
        )
        assertEquals(
            "R za",
            GroupLogic.sanitizeNameForMessage(
                buried, "Member"
            )
        )
        // Full 80 real chars survive behind invisibles.
        val long = "\u202E".repeat(200) + "x".repeat(100)
        assertEquals(
            80, boundedCleanedNameOrNull(long)?.length
        )
        // Backup: over-cap stripped core still refuses;
        // window-cut with more real text refuses
        // instead of aliasing the prefix.
        assertNull(
            BackupCodec.boundedBackupNameSpan(
                "x".repeat(100)
            )
        )
        assertNull(
            BackupCodec.boundedBackupNameSpan(
                "R" + "\u202E".repeat(5_000) + "za"
            )
        )
        // Twin: legit padded name still spans.
        assertEquals(
            "Ali",
            BackupCodec.boundedBackupNameSpan("  Ali  ")
        )
    }

    // F5 P3: earliest judges ONE valid range,
    // timezone-safe.
    @Test
    fun earliestOneRangeTimezoneSafe() {
        val today = LocalDate.of(2026, 12, 16)
        assertTrue(
            BackupCodec.isValidDateKey("2000-01-01", today)
        )
        assertFalse(
            BackupCodec.isValidDateKey("1999-12-31", today)
        )
        assertTrue(
            BackupCodec.isValidDateKey("2026-12-18", today)
        )
        assertFalse(
            BackupCodec.isValidDateKey("2026-12-19", today)
        )
        assertEquals(
            "2026-12-18", BackupCodec.maxValidDateKey(today)
        )
        // East of UTC: 2000-01-01 parses to a millis
        // floor backup encode accepts, same date.
        val east = ZoneId.of("Pacific/Kiritimati")
        val millis = DuroodRepository
            .parseEarliestDateKeyMillis(
                "2000-01-01", east, today
            )
        assertEquals(BackupCodec.MIN_MILLIS, millis)
        assertTrue(
            BackupCodec.isAllowedMillis(
                millis!!, 1_800_000_000_000L
            )
        )
        // Display: today+3..+7 no longer shows as a
        // started day (DAO/backup refuse past +2);
        // today+2 does; 2000-01-01 does.
        val now = today.atStartOfDay(
            ZoneId.systemDefault()
        ).toInstant().toEpochMilli()
        fun started(key: String) = computeStartDateFormatted(
            days = listOf(
                DailyCountEntity(
                    userId = "u1", dateKey = key,
                    count = 10L
                )
            ),
            profile = UserProfileEntity(
                userId = "u1", displayName = "Rza",
                startedAtMillis = Long.MAX_VALUE
            ),
            accountCreatedAtMillis = 0L,
            nowMillis = now
        )
        assertNull(started("2026-12-19"))
        assertEquals("18 Dec 2026", started("2026-12-18"))
        assertEquals("01 Jan 2000", started("2000-01-01"))
        assertNull(started("1999-12-31"))
    }

    // F6 P3: badge raw total clamp + optimistic
    // overflow saturate.
    @Test
    fun badgeClampAndSaturatingAdd() {
        assertEquals(
            MAX_DISPLAY_TOTAL,
            MilestoneBadgeManager.evaluatePureProgress(
                Long.MAX_VALUE
            ).currentTotalCount
        )
        assertEquals(
            0L,
            MilestoneBadgeManager.evaluatePureProgress(
                -5L
            ).currentTotalCount
        )
        assertEquals(
            75_000L,
            MilestoneBadgeManager.evaluatePureProgress(
                75_000L
            ).currentTotalCount
        )
        assertEquals(
            Long.MAX_VALUE,
            saturatingAddLong(Long.MAX_VALUE, 1L)
        )
        assertEquals(
            Long.MIN_VALUE,
            saturatingAddLong(Long.MIN_VALUE, -1L)
        )
        assertEquals(7L, saturatingAddLong(3L, 4L))
    }

    // F7 P4: milestones map-false explicit, empty
    // Iterable legit, string/number canonical judged.
    @Test
    fun milestonesJudgeEdges() {
        // Explicit-false map values are not sent.
        assertEquals(
            emptyList<Long>(),
            GlobalStatsCache.parseMilestoneList(
                mapOf("100000" to false)
            )
        )
        assertEquals(
            emptyList<Long>(),
            GlobalStatsCache.parseMilestoneList(
                mapOf("100000" to 0)
            )
        )
        assertEquals(
            emptyList<Long>(),
            GlobalStatsCache.parseMilestoneList(
                mapOf("100000" to "false")
            )
        )
        assertEquals(
            listOf(100_000L),
            GlobalStatsCache.parseMilestoneList(
                mapOf("100000" to true)
            )
        )
        // All-false canonical map = legit empty, wins
        // over stale alias.
        assertEquals(
            emptyList<Long>(),
            GlobalStatsCache.parseMilestoneAliases(
                mapOf(
                    "sentMilestones" to
                        mapOf("100000" to false),
                    "milestonesSent" to listOf(100_000L)
                )
            )
        )
        // Empty non-Collection Iterable is legit empty.
        val emptyIterable = Iterable<Long> {
            emptyList<Long>().iterator()
        }
        assertEquals(
            emptyList<Long>(),
            GlobalStatsCache.parseMilestoneAliases(
                mapOf(
                    "sentMilestones" to emptyIterable,
                    "milestonesSent" to listOf(100_000L)
                )
            )
        )
        // String/number canonical judged and wins.
        assertEquals(
            listOf(100_000L),
            GlobalStatsCache.parseMilestoneAliases(
                mapOf(
                    "sentMilestones" to "100000",
                    "milestonesSent" to listOf(5L)
                )
            )
        )
        assertEquals(
            listOf(100_000L),
            GlobalStatsCache.parseMilestoneAliases(
                mapOf("sentMilestones" to 100_000)
            )
        )
        assertEquals(
            listOf(100_000L, 200_000L),
            GlobalStatsCache.parseMilestoneAliases(
                mapOf(
                    "sentMilestones" to "100000,200000"
                )
            )
        )
        assertEquals(
            listOf(1_000_000L),
            GlobalStatsCache.parseMilestoneAliases(
                mapOf("sentMilestones" to "1,000,000")
            )
        )
        // Junk scalar still falls through.
        assertEquals(
            listOf(100_000L),
            GlobalStatsCache.parseMilestoneAliases(
                mapOf(
                    "sentMilestones" to "junk",
                    "milestones" to listOf(100_000L)
                )
            )
        )
    }
}
