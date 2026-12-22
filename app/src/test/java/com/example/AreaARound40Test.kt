package com.example

import com.example.badges.MilestoneBadgeManager
import com.example.data.BackupCodec
import com.example.data.DuroodRepository
import com.example.data.GlobalStatsCache
import com.example.data.local.DailyCountEntity
import com.example.data.local.UserProfileEntity
import com.example.ui.MainUiState
import com.example.ui.computeStartDateFormatted
import com.example.ui.components.formatOfflineSyncBadgeLabel
import com.example.ui.components.formatSyncTime
import com.example.ui.components.homeLastSyncedSubtext
import com.example.ui.components.settingsSyncStatusLine
import com.example.ui.screens.formatTime12h
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 40 Area A regression tests (written, not run here).
// Triage C: org.json / SettingsScreen clinit need Android shadows.
@RunWith(RobolectricTestRunner::class)
class AreaARound40Test {

    private val mega = "x".repeat(100_000)

    // F1: only the minted shape (16 lowercase hex,
    // since Round 17) is trusted as the device key;
    // anything else reads as absent and re-mints.
    @Test
    fun deltaDeviceKeyShapeValidated() {
        assertEquals(
            "0123456789abcdef",
            DuroodRepository.validDeltaDeviceKey(
                "0123456789abcdef"
            )
        )
        assertNull(DuroodRepository.validDeltaDeviceKey(null))
        assertNull(DuroodRepository.validDeltaDeviceKey(""))
        assertNull(
            DuroodRepository.validDeltaDeviceKey("device")
        )
        assertNull(
            DuroodRepository.validDeltaDeviceKey(
                "0123456789ABCDEF"
            )
        )
        assertNull(
            DuroodRepository.validDeltaDeviceKey(
                "0123456789abcdef0"
            )
        )
        assertNull(DuroodRepository.validDeltaDeviceKey(mega))
        assertNull(
            DuroodRepository.validDeltaDeviceKey(
                "0123456789abcdeg"
            )
        )
    }

    // F2: raw-length judge before trim/replace/parse
    // for cloud numerics and milestone entries; the
    // cached milestone string is judged before split
    // and one over-cap entry corrupts it whole.
    @Test
    fun globalStatsRawLengthJudgedBeforeParse() {
        val fetchedAt = System.currentTimeMillis()
        // Mega numeric string: rejected, not parsed.
        assertNull(
            GlobalStatsCache.parseGlobalStatsDocument(
                true,
                mapOf(
                    "totalCount" to "9".repeat(100_000),
                    "userCount" to 10L
                ),
                fetchedAt
            )
        )
        // Mega whitespace padding is raw-judged too.
        assertNull(
            GlobalStatsCache.parseGlobalStatsDocument(
                true,
                mapOf(
                    "totalCount" to " ".repeat(100_000) + "5",
                    "userCount" to 10L
                ),
                fetchedAt
            )
        )
        // Normal string numerics still parse.
        val ok = GlobalStatsCache.parseGlobalStatsDocument(
            true,
            mapOf(
                "totalCount" to " 1,234 ",
                "userCount" to "10"
            ),
            fetchedAt
        )
        assertEquals(1_234L, ok?.totalCount)
        assertEquals(10L, ok?.userCount)
        // Milestone entries: mega entry dropped,
        // normal prefixed/comma entries kept.
        assertEquals(
            listOf(50_000L, 100_000L),
            GlobalStatsCache.parseMilestoneList(
                listOf(
                    "milestone_50,000",
                    "9".repeat(100_000),
                    100_000L
                )
            )
        )
        // Cached milestones: normal round-trip shape.
        assertEquals(
            listOf(50_000L, 100_000L),
            GlobalStatsCache.parseCachedMilestones(
                "100000,50000,50000"
            )
        )
        assertEquals(
            emptyList<Long>(),
            GlobalStatsCache.parseCachedMilestones(null)
        )
        // Mega cached string: empty, never split whole.
        assertEquals(
            emptyList<Long>(),
            GlobalStatsCache.parseCachedMilestones(
                "1,".repeat(100_000)
            )
        )
        // One over-cap entry corrupts the whole cache.
        assertEquals(
            emptyList<Long>(),
            GlobalStatsCache.parseCachedMilestones(
                "50000," + "9".repeat(100)
            )
        )
    }

    // F3: badge timestamps raw-capped before split;
    // over-cap reads empty, real writes parse whole.
    @Test
    fun badgeTimestampsRawCappedBeforeSplit() {
        assertEquals(
            mapOf(1 to 1_700_000_000_000L, 200 to 1_800_000_000_000L),
            // Round 57 F6: plausible-range judge
            // — judged at the later stamp's time.
            MilestoneBadgeManager.parseTimestamps(
                "1:1700000000000;200:1800000000000",
                nowMillis = 1_800_000_000_000L
            )
        )
        assertTrue(
            MilestoneBadgeManager.parseTimestamps(null)
                .isEmpty()
        )
        assertTrue(
            MilestoneBadgeManager.parseTimestamps(
                "1:1700000000000;".repeat(100_000)
            ).isEmpty()
        )
        assertTrue(
            MilestoneBadgeManager.parseTimestamps(
                " ".repeat(100_000)
            ).isEmpty()
        )
    }

    // F4: pending-delta record raw-capped before
    // split/parse; over-cap reads as no record.
    @Test
    fun pendingDeltaRawCappedBeforeSplit() {
        val record = DuroodRepository.decodePendingDeltaPush(
            "t123-abcdef|110|1700000000000|100"
        )
        assertEquals(110L, record?.snapshotCount)
        assertEquals(100L, record?.baseline)
        assertNull(DuroodRepository.decodePendingDeltaPush(null))
        assertNull(
            DuroodRepository.decodePendingDeltaPush(
                "a|".repeat(100_000)
            )
        )
        assertNull(
            DuroodRepository.decodePendingDeltaPush(
                "id|" + "9".repeat(100_000) + "|1|1"
            )
        )
    }

    // F5: bounded non-whitespace span judge — padded
    // valid fields still restore, mega spans reject
    // without a whole-field trim/parse.
    @Test
    fun backupBoundedTrimmedSpan() {
        assertEquals(
            "abc",
            BackupCodec.boundedTrimmedSpan("  abc  ", 80)
        )
        assertEquals(
            "abc",
            BackupCodec.boundedTrimmedSpan(
                " ".repeat(100_000) + "abc" +
                    " ".repeat(100_000),
                80
            )
        )
        assertEquals(
            "",
            BackupCodec.boundedTrimmedSpan(
                " ".repeat(100_000), 80
            )
        )
        assertNull(
            BackupCodec.boundedTrimmedSpan(mega, 80)
        )
        assertNull(
            BackupCodec.boundedTrimmedSpan(
                "a" + " ".repeat(100_000) + "b", 80
            )
        )
    }

    @Test
    fun backupDecodeMegaFieldsBoundedPaddedValidKept() {
        // Triage A (round-2): pad INSIDE the
        // 4096-char name strip window (Round 56) —
        // a name first appearing after 50k spaces
        // reads absent by design (see Round 41).
        val paddedName = " ".repeat(2_000) + "Rza" +
            " ".repeat(2_000)
        val json = JSONObject().apply {
            put("app", " ".repeat(10_000) + "1 Crore")
            put("version", 2)
            put(
                "profile",
                JSONObject().apply {
                    put("displayName", paddedName)
                    put("themeMode", " ".repeat(50_000))
                }
            )
            put(
                "dailyCounts",
                org.json.JSONArray().apply {
                    put(
                        JSONObject().apply {
                            put(
                                "dateKey",
                                " 2026-12-01 "
                            )
                            // Padded valid numeric string.
                            put(
                                "count",
                                " ".repeat(50_000) + "42"
                            )
                        }
                    )
                    put(
                        JSONObject().apply {
                            put("dateKey", "2026-12-02")
                            // Mega digits: dropped.
                            put("count", "9".repeat(100_000))
                        }
                    )
                    put(
                        JSONObject().apply {
                            put("dateKey", mega)
                            put("count", 1)
                        }
                    )
                }
            )
            put(
                "customCounters",
                org.json.JSONArray().apply {
                    put(
                        JSONObject().apply {
                            put("id", "counter-1")
                            put("name", paddedName)
                            put("targetCount", 100)
                            put("currentCount", 5)
                        }
                    )
                    put(
                        JSONObject().apply {
                            put("id", mega)
                            put("name", "Bad")
                            put("targetCount", 100)
                            put("currentCount", 5)
                        }
                    )
                    put(
                        JSONObject().apply {
                            put("id", "counter-2")
                            put("name", mega)
                            put("targetCount", 100)
                            put("currentCount", 5)
                        }
                    )
                }
            )
        }.toString()
        val payload = BackupCodec.decode(json)
        assertEquals("Rza", payload.displayName)
        // Blank mega theme dropped + counted.
        assertNull(payload.themeMode)
        assertEquals(1, payload.droppedProfileFields)
        assertEquals(
            listOf("2026-12-01" to 42L), payload.days
        )
        assertEquals(2, payload.droppedDays)
        assertEquals(1, payload.customCounters.size)
        assertEquals("Rza", payload.customCounters[0].name)
        assertEquals(2, payload.droppedCounters)
    }

    // F6: corrupt profile/counter names and ids are
    // bounded for display/a11y/testTag; normal values
    // verbatim; blank reads as the fallback.
    @Test
    fun corruptNamesAndIdsBoundedForDisplay() {
        assertEquals(
            "Rza", boundedNameForDisplay("Rza", "Friend")
        )
        assertEquals(
            "Friend",
            boundedNameForDisplay(null, "Friend")
        )
        assertEquals(
            "Friend",
            boundedNameForDisplay(
                " ".repeat(100_000), "Friend"
            )
        )
        val capped = boundedNameForDisplay(mega, "Friend")
        assertEquals(80, capped.length)
        assertTrue(capped.endsWith("\u2026"))
        // Exactly at the writer cap: verbatim.
        val atCap = "a".repeat(80)
        assertEquals(
            atCap, boundedNameForDisplay(atCap, "Friend")
        )
        assertEquals(
            "counter-1", boundedIdForTag("counter-1")
        )
        val cappedId = boundedIdForTag(mega)
        assertEquals(40, cappedId.length)
        assertTrue(cappedId.endsWith("\u2026"))
        // MainUiState.displayName (Welcome / Settings /
        // edit seed) is the bounded read.
        val state = MainUiState(
            profile = UserProfileEntity(
                userId = "u1", displayName = mega
            )
        )
        assertEquals(80, state.displayName.length)
        val blankState = MainUiState(
            profile = UserProfileEntity(
                userId = "u1",
                displayName = " ".repeat(100_000)
            )
        )
        assertEquals("Friend", blankState.displayName)
    }

    // F7: corrupt started/synced millis hide instead
    // of crashing / showing nonsense; reminder times
    // coerce at format.
    @Test
    fun corruptProfileNumericsBounded() {
        val now = 1_800_000_000_000L
        // Out-of-Instant-range startedAt: no crash,
        // line hides (no other source).
        assertNull(
            computeStartDateFormatted(
                days = emptyList(),
                profile = UserProfileEntity(
                    userId = "u1",
                    displayName = "Rza",
                    startedAtMillis = Long.MAX_VALUE
                ),
                accountCreatedAtMillis = 0L,
                nowMillis = now
            )
        )
        // Corrupt startedAt falls through to the
        // earliest real day.
        val fromDay = computeStartDateFormatted(
            days = listOf(
                DailyCountEntity(
                    userId = "u1",
                    dateKey = "2026-01-02",
                    count = 10L
                )
            ),
            profile = UserProfileEntity(
                userId = "u1",
                displayName = "Rza",
                startedAtMillis = Long.MAX_VALUE
            ),
            accountCreatedAtMillis = Long.MAX_VALUE,
            nowMillis = now
        )
        assertEquals("02 Jan 2026", fromDay)
        // Plausible startedAt still shows.
        val started = computeStartDateFormatted(
            days = emptyList(),
            profile = UserProfileEntity(
                userId = "u1",
                displayName = "Rza",
                startedAtMillis = 1_767_225_600_000L
            ),
            accountCreatedAtMillis = 0L,
            nowMillis = now
        )
        assertTrue(started != null)
        // Synced: corrupt far-future / ancient hide;
        // modest future still shows its date.
        assertEquals(
            "Not synced yet",
            formatSyncTime(Long.MAX_VALUE, now)
        )
        assertEquals(
            "Not synced yet", formatSyncTime(1_000L, now)
        )
        assertTrue(
            formatSyncTime(now + 3_600_000L, now) !=
                "Not synced yet"
        )
        assertEquals(
            "Not synced yet",
            settingsSyncStatusLine(Long.MAX_VALUE, false)
        )
        assertEquals(
            "Nothing pending",
            homeLastSyncedSubtext(false, Long.MAX_VALUE)
        )
        assertEquals(
            "Not synced yet",
            formatOfflineSyncBadgeLabel(
                isOnline = true,
                hasPendingSync = false,
                isSyncing = false,
                lastSyncedAtMillis = Long.MAX_VALUE
            )
        )
        // Reminder format coercion.
        assertEquals("11:59 PM", formatTime12h(25, 90))
        assertEquals("12:00 AM", formatTime12h(-1, -5))
        assertEquals("6:05 PM", formatTime12h(18, 5))
        assertEquals("12:30 PM", formatTime12h(12, 30))
    }
}
