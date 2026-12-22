package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.BackupCodec
import com.example.data.DuroodRepository
import com.example.data.GlobalStatsCache
import com.example.data.local.AppDatabase
import com.example.data.local.CustomCounterEntity
import com.example.data.local.DailyCountEntity
import com.example.data.local.UserProfileEntity
import com.example.data.local.cleanCounterNameInput
import com.example.data.local.healedName
import com.example.data.local.nameNeedsHeal
import com.example.ui.computeStartDateFormatted
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 55 Area A regression tests (written, not
// run here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaARound55Test {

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

    private fun day(key: String) = DailyCountEntity(
        userId = "u1", dateKey = key, count = 10L
    )

    // F1 P3: a corrupt earliest dateKey shadowed the
    // real history in the Started line (min judged
    // before validate) and in the DAO MIN (caller
    // parsed only that one key).
    @Test
    fun earliestDaySkipsCorruptKeys() {
        val now = 1_800_000_000_000L
        val profile = UserProfileEntity(
            userId = "u1", displayName = "Rza",
            startedAtMillis = Long.MAX_VALUE
        )
        assertEquals(
            "31 Dec 2025",
            computeStartDateFormatted(
                days = listOf(
                    day("0001-01-01"),
                    day("!junk"),
                    day("x".repeat(100_000)),
                    day("2026-02-30"),
                    day("2026-01-02"),
                    day("2025-12-31")
                ),
                profile = profile,
                accountCreatedAtMillis = 0L,
                nowMillis = now
            )
        )
        // Twin: corrupt only still hides the line;
        // legit only still shows.
        assertNull(
            computeStartDateFormatted(
                days = listOf(day("0001-01-01"), day("!junk")),
                profile = profile,
                accountCreatedAtMillis = 0L,
                nowMillis = now
            )
        )
        assertEquals(
            "02 Jan 2026",
            computeStartDateFormatted(
                days = listOf(day("2026-01-02")),
                profile = profile,
                accountCreatedAtMillis = 0L,
                nowMillis = now
            )
        )
        // Repository re-judge: ancient / far-future
        // parse but are not plausible earliest days.
        assertNull(
            DuroodRepository.parseEarliestDateKeyMillis(
                "0001-01-01"
            )
        )
        assertNull(
            DuroodRepository.parseEarliestDateKeyMillis(
                "2999-01-01"
            )
        )
        assertNotNull(
            DuroodRepository.parseEarliestDateKeyMillis(
                "2025-12-31"
            )
        )
    }

    @Test
    fun daoEarliestValidDateKey() = runBlocking {
        val uid = "earliest_user"
        assertNull(
            db.dailyCountDao()
                .getEarliestDateKey(uid, "2026-12-31")
        )
        listOf(
            "0001-01-01",
            "!junk",
            "2025-02-29",
            "x".repeat(1_000),
            "2026-01-02",
            "2025-03-01"
        ).forEach { key ->
            db.dailyCountDao().upsertDay(
                DailyCountEntity(
                    userId = uid, dateKey = key, count = 5L
                )
            )
        }
        // NUL-carrying key via raw SQL (a bound
        // string truncates at the NUL on insert).
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO daily_counts (userId, dateKey, " +
                "`count`, pendingSync, isManualEdit, " +
                "updatedAtMillis, dailyTarget, " +
                "lastSyncedCount, metadataPendingSync) " +
                "VALUES ('$uid', " +
                "'2024-01-01' || char(0) || 'junk', " +
                "5, 0, 0, 0, 0, -1, 0)"
        )
        assertEquals(
            "2025-03-01",
            db.dailyCountDao()
                .getEarliestDateKey(uid, "2026-12-31")
        )
        // Twin: a real leap day is a valid earliest.
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = "leap_user",
                dateKey = "2024-02-29",
                count = 5L
            )
        )
        assertEquals(
            "2024-02-29",
            db.dailyCountDao()
                .getEarliestDateKey("leap_user", "2026-12-31")
        )
        Unit
    }

    // F2 P3: invisible/bidi-only names were accepted
    // by every name judge; embedded RLO reordered
    // the displayed name. ONE strip decides, with
    // internal Urdu ZWNJ / emoji ZWJ preserved.
    @Test
    fun invisibleNamesFallBackLegitNamesStay() {
        val urduZwnj = "محمد\u200Cرضا"
        val emojiZwj = "👨\u200D👩"
        // Display judge.
        assertEquals(
            "Friend",
            boundedNameForDisplay("\u202E", "Friend")
        )
        assertEquals(
            "Friend",
            boundedNameForDisplay("\u0378\u0379", "Friend")
        )
        assertEquals(
            "Friend",
            boundedNameForDisplay("\u200B\u2060\uFEFF", "Friend")
        )
        assertEquals(
            "Friend",
            boundedNameForDisplay("\u200C\u200D", "Friend")
        )
        assertEquals(
            "Friend",
            boundedNameForDisplay("\u064B", "Friend")
        )
        assertEquals(
            "Rza",
            boundedNameForDisplay(
                " ".repeat(80) + "Rza", "Friend"
            )
        )
        assertEquals(
            "Rza evil",
            boundedNameForDisplay("Rza\u202Eevil", "Friend")
        )
        assertEquals(
            urduZwnj,
            boundedNameForDisplay(urduZwnj, "Friend")
        )
        assertEquals(
            emojiZwj,
            boundedNameForDisplay(emojiZwj, "Friend")
        )
        assertEquals(
            " Ali ", boundedNameForDisplay(" Ali ", "Friend")
        )
        assertEquals(
            "Friend",
            boundedNameForDisplay(
                " ".repeat(100_000), "Friend"
            )
        )
        val capped = boundedNameForDisplay(
            "x".repeat(100_000), "Friend"
        )
        assertEquals(80, capped.length)
        assertTrue(capped.endsWith("\u2026"))
        // Writer clean judge.
        assertNull(
            DuroodRepository.boundedCleanNameOrNull("\u202E")
        )
        assertNull(
            DuroodRepository.boundedCleanNameOrNull("\u0378")
        )
        assertEquals(
            "Rza",
            DuroodRepository.boundedCleanNameOrNull(
                "\u202E\u200B Rza"
            )
        )
        assertEquals(
            urduZwnj,
            DuroodRepository.boundedCleanNameOrNull(urduZwnj)
        )
        assertEquals(
            "Friend",
            DuroodRepository.cleanProfileName("\u202E")
        )
        // State/status name judges.
        assertNull(boundedNonBlankOrNull("\u202E"))
        assertEquals(" Ali ", boundedNonBlankOrNull(" Ali "))
        assertEquals(
            "Friend", boundedTrimmedName("\u0378", "Friend")
        )
        assertEquals(
            urduZwnj, boundedTrimmedName(urduZwnj, "Friend")
        )
        // Heal judges.
        assertTrue(nameNeedsHeal("\u202E"))
        assertTrue(nameNeedsHeal("Rza\u202Eevil"))
        assertFalse(nameNeedsHeal(urduZwnj))
        assertFalse(nameNeedsHeal(" Zikr "))
        assertEquals("Counter", healedName("\u202E", "Counter"))
        assertEquals(
            urduZwnj, healedName(urduZwnj, "Counter")
        )
        assertEquals(
            "Old", cleanCounterNameInput("\u202E", "Old")
        )
        assertEquals(
            urduZwnj, cleanCounterNameInput(urduZwnj, "Old")
        )
    }

    @Test
    fun backupInvisibleNamesDroppedLegitKept() {
        val urduZwnj = "محمد\u200Cرضا"
        assertNull(BackupCodec.boundedBackupNameSpan("\u202E"))
        assertNull(BackupCodec.boundedBackupNameSpan("\u0378"))
        assertEquals(
            urduZwnj, BackupCodec.boundedBackupNameSpan(urduZwnj)
        )
        val payload = BackupCodec.decode(
            """
            {
              "profile": {"displayName": "\u202E"},
              "dailyCounts": [],
              "customCounters": [
                {"id": "c1", "name": "\u0378",
                 "targetCount": 100, "currentCount": 5},
                {"id": "c2", "name": "$urduZwnj",
                 "targetCount": 100, "currentCount": 5}
              ]
            }
            """.trimIndent()
        )
        assertNull(payload.displayName)
        assertEquals(1, payload.droppedProfileFields)
        assertEquals(1, payload.droppedCounters)
        assertEquals(1, payload.customCounters.size)
        assertEquals(urduZwnj, payload.customCounters[0].name)
        // Encode refuses an invisible-only counter
        // name loudly, like a blank one.
        try {
            BackupCodec.encode(
                profile = null,
                days = emptyList(),
                customCounters = listOf(
                    CustomCounterEntity(
                        id = "c1", userId = "u1",
                        name = "\u202E", targetCount = 100L
                    )
                )
            )
            fail("invisible counter name must refuse encode")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    // F3 P4: zero profile stamps are the absent
    // sentinel — no dropped-field warning. A real
    // invalid stamp still drops+counts.
    @Test
    fun backupZeroProfileStampsNotDropped() {
        val payload = BackupCodec.decode(
            """
            {
              "profile": {
                "displayName": "Tester",
                "dailyTarget": 500,
                "startedAtMillis": 0,
                "displayNameUpdatedAtMillis": 0,
                "dailyTargetUpdatedAtMillis": 0,
                "remindersUpdatedAtMillis": 0,
                "themeUpdatedAtMillis": 0
              },
              "dailyCounts": [],
              "customCounters": []
            }
            """.trimIndent()
        )
        assertEquals(0, payload.droppedProfileFields)
        assertEquals(0L, payload.displayNameUpdatedAtMillis)
        assertEquals(0L, payload.dailyTargetUpdatedAtMillis)
        assertEquals(0L, payload.remindersUpdatedAtMillis)
        assertEquals(0L, payload.themeUpdatedAtMillis)
        // Twin: an ancient non-zero stamp still counts.
        val invalid = BackupCodec.decode(
            """
            {
              "profile": {
                "displayName": "Tester",
                "displayNameUpdatedAtMillis": 12345,
                "themeUpdatedAtMillis": "1700000000000"
              },
              "dailyCounts": [],
              "customCounters": []
            }
            """.trimIndent()
        )
        assertEquals(2, invalid.droppedProfileFields)
        assertEquals(0L, invalid.displayNameUpdatedAtMillis)
        assertEquals(0L, invalid.themeUpdatedAtMillis)
    }

    // F4 P4: a malformed milestones alias shadowed
    // the valid one; first-valid collection wins,
    // a legit empty canonical still beats stale.
    @Test
    fun globalMilestonesFirstValidAlias() {
        assertEquals(
            listOf(100_000L),
            GlobalStatsCache.parseMilestoneAliases(
                mapOf(
                    "sentMilestones" to "junk",
                    "milestonesSent" to listOf(100_000L)
                )
            )
        )
        assertEquals(
            listOf(200_000L),
            GlobalStatsCache.parseMilestoneAliases(
                mapOf(
                    "sentMilestones" to listOf("junk", 0L, -5L),
                    "milestonesSent" to listOf("junk"), // 42 is a valid scalar alias and would win first-valid
                    "milestones" to listOf(200_000L)
                )
            )
        )
        // Legit empty canonical wins over stale alias.
        assertEquals(
            emptyList<Long>(),
            GlobalStatsCache.parseMilestoneAliases(
                mapOf(
                    "sentMilestones" to emptyList<Long>(),
                    "milestonesSent" to listOf(100_000L)
                )
            )
        )
        // Twins: valid canonical unchanged, map form
        // unchanged, absent reads empty.
        assertEquals(
            listOf(100_000L, 1_000_000L),
            GlobalStatsCache.parseMilestoneAliases(
                mapOf(
                    "sentMilestones" to
                        listOf(100_000L, "milestone_1000000"),
                    "milestonesSent" to listOf(5L)
                )
            )
        )
        assertEquals(
            listOf(100_000L),
            GlobalStatsCache.parseMilestoneAliases(
                mapOf(
                    "sentMilestones" to
                        mapOf("100000" to true)
                )
            )
        )
        assertEquals(
            emptyList<Long>(),
            GlobalStatsCache.parseMilestoneAliases(emptyMap())
        )
        // Whole-doc path carries the same judge.
        val parsed = GlobalStatsCache.parseGlobalStatsDocument(
            exists = true,
            data = mapOf(
                "totalCount" to 500_000L,
                "userCount" to 10L,
                "sentMilestones" to "junk",
                "milestones" to listOf(100_000L)
            ),
            fetchedAtMillis = 1_700_000_000_000L
        )
        assertEquals(listOf(100_000L), parsed?.sentMilestones)
    }
}
